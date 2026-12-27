#!/usr/bin/perl
# tests-for: app/src/main/java/com/jawnos/app/JawnPhoneBridge.java app/src/main/java/com/jawnos/app/JawnWebViewActivity.java app/src/main/cpp/JawnWebAndroidJni.cpp app/src/main/cpp/CMakeLists.txt app/src/main/java/com/jawnos/app/JawnWebEngine.java app/src/main/java/com/jawnos/app/JawnNativeWebActivity.java app/src/main/java/com/jawnos/app/JawnWebBridgeHost.java app/src/main/java/com/jawnos/app/JawnWebNotifyHost.java app/src/main/java/com/jawnos/app/JawnWebBridges.java app/src/main/java/com/jawnos/app/JawnWebIntent.java app/src/main/AndroidManifest.xml app/src/main/res/values/strings.xml app/build.gradle
# The A8 native web pilot: the JNI facade over libjawn_web_android.so, the
# SurfaceView activity, the bridge/notify hosts, the parity calls and the
# manifest declaration are all present and wired.
use strict;
use warnings;
use Test::More;

use FindBin;
my $root = "$FindBin::Bin/../..";

sub slurp {
	my ($path) = @_;
	open my $fh, '<', $path or die "$path: $!\n";
	local $/;
	my $text = <$fh>;
	close $fh;
	return $text // '';
}

my $cmake = slurp("$root/app/src/main/cpp/CMakeLists.txt");
like($cmake, qr/JawnWebAndroidJni\.cpp/, 'the web shim is built into libjawnaudio.so');

my $shim = slurp("$root/app/src/main/cpp/JawnWebAndroidJni.cpp");
like($shim, qr/libjawn_web_android\.so/, 'the shim dlopen()s libjawn_web_android.so');
like($shim, qr/jawn_engine_lib::open\(kLibrary/, 'through the runtime-first loader');
like($shim, qr/Java_com_jawnos_app_JawnWebEngine_nativeAttach\b/, 'it exports attach');
like($shim, qr/Java_com_jawnos_app_JawnWebEngine_nativeLoadHtml\b/, 'loadHtml');
like($shim, qr/Java_com_jawnos_app_JawnWebEngine_nativePresent\b/, 'present');
like($shim, qr/Java_com_jawnos_app_JawnWebEngine_nativeTouch\b/, 'touch');
like($shim, qr/Java_com_jawnos_app_JawnWebEngine_nativeImeCommit\b/, 'IME');
like($shim, qr/Java_com_jawnos_app_JawnWebEngine_nativeLifecycle\b/, 'lifecycle');
like($shim, qr/Java_com_jawnos_app_JawnWebEngine_nativeSetBridge\b/, 'the JNI bridge callback');
like($shim, qr/Java_com_jawnos_app_JawnWebEngine_nativeSetNotify\b/, 'the notification callback');
like($shim, qr/Java_com_jawnos_app_JawnWebEngine_nativePermissionRequest\b/, 'permission request');
like($shim, qr/Java_com_jawnos_app_JawnWebEngine_nativeFileChooserOpen\b/, 'the file chooser');
like($shim, qr/Java_com_jawnos_app_JawnWebEngine_nativeAccessibilityJson\b/, 'the accessibility tree');
like($shim, qr/Java_com_jawnos_app_JawnWebEngine_nativeBack\b/, 'Back');
like($shim, qr/Java_com_jawnos_app_JawnWebEngine_nativeSetDisplay\b/, 'display metrics');
like($shim, qr/Java_com_jawnos_app_JawnWebEngine_nativeContentAttach\b/, 'the A8.2 content-process attach');
like($shim, qr/Java_com_jawnos_app_JawnWebEngine_nativeContentLoad\b/, 'content load');
like($shim, qr/Java_com_jawnos_app_JawnWebEngine_nativeContentStep\b/, 'the content step poll');
like($shim, qr/jawn_web_android_content_load/, 'the shim dlsym()s the content-process ABI');
like($shim, qr/jawn_web_android_content_json/, 'and the content facts');

my $facade = slurp("$root/app/src/main/java/com/jawnos/app/JawnWebEngine.java");
like($facade, qr/loadLibrary\("jawnaudio"\)/, 'JawnWebEngine loads the shim');
like($facade, qr/nativeAttach/, 'and wraps attach');
like($facade, qr/nativeLoadHtml/, 'and loadHtml');
like($facade, qr/nativeSetNotify/, 'and the notification host');
like($facade, qr/public static int/, 'with public entry points');
like($facade, qr/public static boolean contentAvailable\(/, 'and reports the content-process surface');
like($facade, qr/public static int contentLoad\(/, 'wraps content load');
like($facade, qr/nativeContentStep/, 'and the step native');

my $activity = slurp("$root/app/src/main/java/com/jawnos/app/JawnNativeWebActivity.java");
like($activity, qr/SurfaceView/, 'the activity owns a SurfaceView');
like($activity, qr/JawnWebEngine\.attach/, 'it attaches the engine surface');
like($activity, qr/JawnWebEngine\.loadHtml/, 'loads the house page');
like($activity, qr/JawnWebEngine\.touch/, 'forwards touches');
like($activity, qr/JawnWebEngine\.lifecycle/, 'follows the Activity lifecycle');
like($activity, qr/JawnWebEngine\.back/, 'and handles hardware Back');
like($activity, qr/JawnWebBridges\.build/, 'builds the app bridges for the page');
like($activity, qr/JawnWebEngine\.contentAttach/, 'it can attach the A8.2 content process');
like($activity, qr/JawnWebEngine\.contentLoad/, 'and load the page through it');
like($activity, qr/libjawn_web_host\.so/, 'spawning the staged guest binary');
like($activity, qr/JawnWebEngine\.contentStep/, 'and poll it for crashes');

like(slurp("$root/app/src/main/java/com/jawnos/app/JawnWebBridgeHost.java"),
	qr/com\/jawnos\/app\/JawnSms/, 'the bridge host maps the engine classes');
like(slurp("$root/app/src/main/java/com/jawnos/app/JawnWebNotifyHost.java"),
	qr/JawnNotify\.channel/, 'the notify host uses JawnNotify naming');

my $manifest = slurp("$root/app/src/main/AndroidManifest.xml");
like($manifest, qr/android:name="\.app\.JawnNativeWebActivity"/,
	'the native web activity is declared');
like($manifest, qr/jawn_native_web_label/, 'with its own label');
like(slurp("$root/app/src/main/res/values/strings.xml"), qr/jawn_native_web_label/,
	'and the label string exists');

my $phone_bridge = slurp("$root/app/src/main/java/com/jawnos/app/JawnPhoneBridge.java");
like($phone_bridge, qr/static String presidentCookie\(Context app, String origin, int port, boolean forceMint\)/,
	'the session cookie can be force-minted from the ticket');
like($phone_bridge, qr/raw\.substring\(at\)/,
	'the minted cookie is stored with its server attributes');
like($activity, qr/engineError/,
	'the activity logs the engine failure summary after loadHtml');
like($activity, qr/presidentCookie\(this, base, port, attempt > 0\)/,
	'a 401 retry force-mints the session cookie');
like($activity, qr/Max-Age=0; expires=.*path=\/; Secure; HttpOnly/,
	'clearing the session cookie uses the secure attributes');
like(slurp("$root/app/src/main/java/com/jawnos/app/JawnWebViewActivity.java"),
	qr/copySessionToLoopback\(manager\);\n\s*if \(hasSession\(manager\)\)/,
	'the loopback destination copies a domain session before checking it');

done_testing();
