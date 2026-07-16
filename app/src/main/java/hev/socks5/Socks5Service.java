/*
 ============================================================================
 Name        : Socks5Service.java
 Author      : hev <r@hev.cc>
 Copyright   : Copyright (c) 2024 hev
 Description : Socks5 Service
 ============================================================================
 */

package hev.socks5;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ResultReceiver;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;

public class Socks5Service extends Service {
	private native void Socks5StartService(String config_path, long network_handle);
	private static native void Socks5StopService();

	public static final String ACTION_START = "hev.socks5.START";
	public static final String ACTION_STOP = "hev.socks5.STOP";
	public static final String EXTRA_RECEIVER = "hev.socks5.RECEIVER";
	public static final int RESULT_CODE_OK = 0;
	public static final int RESULT_CODE_ERROR = -1;

	private static final String TAG = "Socks5Service";

	private ConnectivityManager.NetworkCallback networkCallback;
	private ConnectivityManager connectivityManager;

	static {
		System.loadLibrary("hev-socks5-server");
	}

	public class Socks5Binder extends Binder {
		Socks5Service getService() {
			return Socks5Service.this;
		}
	}

	private final IBinder mBinder = new Socks5Binder();
	private boolean started = false;
	private ResultReceiver receiver = null;

	@Override
	public IBinder onBind(Intent intent) {
		return mBinder;
	}

	@Override
	public int onStartCommand(Intent intent, int flags, int startId) {
		if (intent != null && ACTION_STOP.equals(intent.getAction())) {
			stopService();
			return START_NOT_STICKY;
		}

		this.receiver = intent.getParcelableExtra(EXTRA_RECEIVER);
		startService();
		return START_STICKY;
	}

	public void startService() {
		if (started) {
			Log.d(TAG, "Service is already started.");
			return;
		}

		connectivityManager = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);

		NetworkRequest request = new NetworkRequest.Builder()
				.addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
				.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
				.build();

		networkCallback = new ConnectivityManager.NetworkCallback() {
			@Override
			public void onAvailable(@NonNull Network network) {
				super.onAvailable(network);
				Log.d(TAG, "Cellular network available.");
				// No longer binding process, just proceeding with the network object.
				proceedWithStartup(network);
			}

			@Override
			public void onUnavailable() {
				super.onUnavailable();
				Log.e(TAG, "Cellular network unavailable.");
				notifyFailure();
			}

			@Override
			public void onLost(@NonNull Network network) {
				super.onLost(network);
				Log.e(TAG, "Cellular network lost. Stopping service.");
				stopService();
			}
		};

		Log.d(TAG, "Requesting cellular network...");
		connectivityManager.requestNetwork(request, networkCallback);
	}

	private void proceedWithStartup(Network network) {
		String listenAddress = getWiFiIPv4Address();
		if (listenAddress == null) {
			Log.e(TAG, "Failed to get Wi-Fi IP address.");
			notifyFailure();
			return;
		}
		Preferences prefs = new Preferences(this);
		File confFile = new File(getCacheDir(), "socks5.conf");
		File logFile = new File(getCacheDir(), "socks5.log");
		try {
			confFile.createNewFile();
			logFile.createNewFile();
			FileOutputStream fos = new FileOutputStream(confFile, false);

			String conf = "main:\n" +
					"  workers: " + prefs.getWorkers() + "\n" +
					"  port: " + prefs.getListenPort() + "\n" +
					"  listen-address: '" + listenAddress + "'\n" +
					"  udp-port: " + prefs.getUDPListenPort() + "\n" +
					"  udp-listen-address: '" + listenAddress + "'\n" +
					"  listen-ipv6-only: " + prefs.getListenIPv6Only() + "\n" +
					"  bind-address-v4: '" + prefs.getBindIPv4Address() + "'\n" +
					"  bind-address-v6: '" + prefs.getBindIPv6Address() + "'\n" +
					"  bind-interface: '" + prefs.getBindInterface() + "'\n";

			conf += "misc:\n" +
					"  task-stack-size: " + prefs.getTaskStackSize() + "\n" +
					"  log-level: debug\n" +
					"  log-file: " + logFile.getAbsolutePath() + "\n";

			if (!prefs.getAuthUsername().isEmpty() && !prefs.getAuthPassword().isEmpty()) {
				conf += "auth:\n" +
						"  username: '" + prefs.getAuthUsername() + "'\n" +
						"  password: '" + prefs.getAuthPassword() + "'\n";
			}

			fos.write(conf.getBytes());
			fos.close();
		} catch (IOException e) {
			Log.e(TAG, "Failed to create config file.", e);
			notifyFailure();
			return;
		}

		Socks5StartService(confFile.getAbsolutePath(), network.getNetworkHandle());
		prefs.setEnable(true);
		started = true;

		// Notify UI that service started successfully
		if (receiver != null) {
			receiver.send(RESULT_CODE_OK, null);
		}

		String channelName = "socks5";
		initNotificationChannel(channelName);
		createNotification(channelName);
	}

	private String getWiFiIPv4Address() {
		if (connectivityManager == null) return null;

		for (Network network : connectivityManager.getAllNetworks()) {
			NetworkCapabilities caps = connectivityManager.getNetworkCapabilities(network);
			if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
				for (LinkAddress addr : connectivityManager.getLinkProperties(network).getLinkAddresses()) {
					InetAddress inetAddress = addr.getAddress();
					if (inetAddress instanceof Inet4Address) {
						return inetAddress.getHostAddress();
					}
				}
			}
		}
		return null;
	}

	private void onServiceStarted(boolean success) {
		Log.d(TAG, "onServiceStarted: isSuccess: " + success);
		if (receiver != null) {
			int resultCode = success ? RESULT_CODE_OK : RESULT_CODE_ERROR;
			receiver.send(resultCode, null);
		}
		if (!success) {
			stopSelf();
		}
	}

	private void notifyFailure() {
		if (receiver != null) {
			receiver.send(RESULT_CODE_ERROR, null);
		}
		stopSelf();
	}

	@Override
	public void onDestroy() {
		super.onDestroy();
		stopService();
	}

	public void stopService() {
		if (!started) {
			// If service was requested to start but failed before 'started' flag was set
			if (connectivityManager != null && networkCallback != null) {
				Log.d(TAG, "Unregistering network callback for a non-started service.");
				connectivityManager.unregisterNetworkCallback(networkCallback);
				networkCallback = null;
			}
			return;
		}

		if (connectivityManager != null && networkCallback != null) {
			Log.d(TAG, "Unregistering network callback.");
			connectivityManager.unregisterNetworkCallback(networkCallback);
			networkCallback = null;
		}

		stopForeground(true);
		Socks5StopService();
		System.exit(0);
	}

	private void createNotification(String channelName) {
		Intent i = new Intent(this, MainActivity.class);
		i.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
		PendingIntent pi = PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE);
		NotificationCompat.Builder notification = new NotificationCompat.Builder(this, channelName);
		Notification notify = notification
				.setContentTitle(getString(R.string.app_name))
				.setSmallIcon(android.R.drawable.sym_def_app_icon)
				.setContentIntent(pi)
				.build();
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
			startForeground(1, notify);
		} else {
			startForeground(1, notify, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
		}
	}

	private void initNotificationChannel(String channelName) {
		NotificationManager notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
			CharSequence name = getString(R.string.app_name);
			NotificationChannel channel = new NotificationChannel(channelName, name, NotificationManager.IMPORTANCE_DEFAULT);
			notificationManager.createNotificationChannel(channel);
		}
	}
}
