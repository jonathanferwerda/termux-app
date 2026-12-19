# tests-for: app/src/main/AndroidManifest.xml app/src/main/java/com/jawnos/app/DeviceService.java app/src/main/java/com/jawnos/app/JawnNfcBridge.java app/src/main/java/com/jawnos/app/JawnVoip.java app/src/main/java/com/jawnos/app/JawnSms.java app/src/main/java/com/jawnos/app/JawnSmsReceivedReceiver.java app/src/main/java/com/jawnos/app/JawnPermissionsActivity.java
# covers:    the native capability surface stays wired: every risky component
#           and permission is declared, the device bridge dispatches each new
#           verb, the BLE/Telecom guards are present, and the NFC bridge still
#           exposes its write path. Static contract only; runtime is on-device.

use strict;
use warnings;

use FindBin;
use Test::More;
use File::Slurp qw(read_file);

my $root = "$FindBin::Bin/../..";
my $manifest = read_file("$root/app/src/main/AndroidManifest.xml");
my $device   = read_file("$root/app/src/main/java/com/jawnos/app/DeviceService.java");
my $nfc      = read_file("$root/app/src/main/java/com/jawnos/app/JawnNfcBridge.java");
my $voip     = read_file("$root/app/src/main/java/com/jawnos/app/JawnVoip.java");

for my $perm (qw(
	BLUETOOTH_SCAN BLUETOOTH_CONNECT ACTIVITY_RECOGNITION MANAGE_OWN_CALLS
	UWB_RANGING RANGING FOREGROUND_SERVICE_MEDIA_PLAYBACK
	FOREGROUND_SERVICE_CONNECTED_DEVICE FOREGROUND_SERVICE_MEDIA_PROJECTION
	health.READ_STEPS health.READ_HEART_RATE health.READ_SLEEP health.READ_DISTANCE health.READ_TOTAL_CALORIES_BURNED
)) {
	like($manifest, qr/android\.permission\.\Q$perm\E/, "the manifest asks for $perm");
}

for my $component (qw(
	JawnBlePresenceService JawnHceService JawnCredentialActivity
	JawnMediaBrowserService JawnConnectionService JawnDreamService
	JawnDeviceAdminReceiver JawnUsbReceiver JawnPlaybackCaptureActivity
	JawnDisplayActivity JawnActivityReceiver JawnKioskActivity
	JawnNfcReaderActivity JawnDashboardWidget JawnQuickWidget
	JawnListenTileService JawnHouseTileService
)) {
	like($manifest, qr/\.app\.\Q$component\E/, "the manifest declares $component");
}

like($manifest, qr/android\.permission\.BIND_NFC_SERVICE/, 'HCE is bound as an NFC service');
like($manifest, qr/android\.permission\.BIND_DREAM_SERVICE/, 'the dream is bound as a dream service');
like($manifest, qr/android\.permission\.BIND_DEVICE_ADMIN/, 'the admin receiver is bound');
like($manifest, qr/android\.permission\.BIND_TELECOM_CONNECTION_SERVICE/, 'the call service is bound');
like($manifest, qr/android\.permission\.BIND_COMPANION_DEVICE_SERVICE/, 'companion presence is bound');
like($manifest, qr/android\.permission\.BIND_QUICK_SETTINGS_TILE/, 'the tiles are bound');
unlike($manifest, qr/BIND_NOTIFICATION_ASSISTANT_SERVICE/, 'the system-API assistant role is not claimed');
unlike($manifest, qr/CREDENTIAL_MANAGER_SET_ORIGIN/, 'the signature origin permission is not claimed');

for my $verb (qw(
	ble.presence_start ble.presence_status ble.associate
	health.read health.status auth.passkey_available auth.passkey_create
	media.nowplaying media.control nfc.hce_status nfc.reader_start
	usb.list usb.bulk image.ocr audio.playback_capture
	display.list display.present uwb.status uwb.range_start
	voip.register voip.call device.owner_status
	notification.progress_start activity.start activity.status
)) {
	like($device, qr/"\Q$verb\E"/, "DeviceService dispatches $verb");
}

like($device, qr/filters_required/, 'BLE presence refuses an empty filter');
like($voip, qr/confirm_required/, 'VoIP asks for confirmation');
like($voip, qr/not_self_managed/, 'VoIP refuses a non-self-managed account');
like($nfc, qr/public String write\(String json\)/, 'the NFC bridge still exposes write');
like($nfc, qr/writeTag\(/, 'and writes an NDEF message');

# The exported receivers that accept house-only traffic (a forged MMS file, an
# alarm ring/dismiss) must require the app's signature permission. JawnWakeReceiver
# is deliberately absent: adb must still reach it.
my $receiver_block = sub {
	my ($name) = @_;
	for my $part (split /<receiver/, $manifest) {
		return $part if $part =~ /android:name="\.app\.\Q$name\E"/;
	}
	return '';
};
for my $name (qw(JawnMmsReceiver JawnClockReceiver)) {
	my $block = $receiver_block->($name);
	like($block,
		qr/android:permission="com\.jawnos\.app\.permission\.JAWN_INTERNAL"/,
		"$name requires the internal signature permission");
}

# The non-default messages path: Android sends SMS_DELIVER to the default app
# alone, and SMS_RECEIVED to every other app with RECEIVE_SMS. The app reads
# the shared telephony store with READ_SMS (the default app's rows), triggered
# by that receiver, a ContentObserver on both providers, and a catch-up read
# that takes the missed rows since the last cursor.
my $sms = read_file("$root/app/src/main/java/com/jawnos/app/JawnSms.java");
my $received = read_file("$root/app/src/main/java/com/jawnos/app/JawnSmsReceivedReceiver.java");
my $perms_activity = read_file("$root/app/src/main/java/com/jawnos/app/JawnPermissionsActivity.java");
like($manifest, qr/android:name="\.app\.JawnSmsReceivedReceiver"[^>]*android:permission="android\.permission\.BROADCAST_SMS"/s,
	'the SMS_RECEIVED receiver is exported to the system only');
like($manifest, qr/android\.provider\.Telephony\.SMS_RECEIVED/, 'the manifest listens for SMS_RECEIVED');
like($received, qr/Telephony\.Sms\.Intents\.SMS_RECEIVED_ACTION/, 'the receiver handles SMS_RECEIVED');
like($received, qr/JawnSms\.isDefaultSmsApp\(context\)/, 'it stays quiet when the app is the default');
like($received, qr/JawnPhoneBridge\.notifyHouse\(app, "sms"\)/, 'and asks the house to read the store');
like($sms, qr/public static boolean isDefaultSmsApp\(Context context\)/, 'the role check works without an Activity');
like($perms_activity, qr/Manifest\.permission\.RECEIVE_SMS/, 'the permission screen asks for RECEIVE_SMS');
like($perms_activity, qr/DeviceService\.armSmsBridge\(this\)/, 'a grant arms the store bridge');
like($device, qr/Telephony\.Sms\.CONTENT_URI, true, smsStoreObserver/, 'DeviceService observes the SMS store');
like($device, qr/Telephony\.Mms\.CONTENT_URI, true, mmsStoreObserver/, 'DeviceService observes the MMS store');
like($device, qr/SMS_CATCHUP_MS/, 'a catch-up fires while the app is not the default');
like($device, qr/args\.optLong\("since"/, 'the SMS store read takes a since cursor');
like($device, qr/args\.optLong\("after_id"/, 'and a row id tie-break');
like($device, qr/message\.put\("id", cursor\.getLong\(0\)\)/, 'each SMS row carries its provider id');

done_testing();
