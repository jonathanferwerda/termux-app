# tests-for: app/src/main/AndroidManifest.xml app/src/main/java/com/jawnos/app/DeviceService.java app/src/main/java/com/jawnos/app/JawnNfcBridge.java app/src/main/java/com/jawnos/app/JawnVoip.java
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

done_testing();
