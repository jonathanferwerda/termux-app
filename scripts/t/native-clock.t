#!/usr/bin/perl
# tests-for: app/src/main/cpp/JawnNativeUiJni.cpp app/src/main/cpp/CMakeLists.txt app/src/main/java/com/jawnos/app/JawnNativeUi.java app/src/main/java/com/jawnos/app/JawnNativeClockActivity.java app/src/main/AndroidManifest.xml app/src/main/res/values/strings.xml app/build.gradle
# The phone's native Clock screen pilot: the Activity, JNI facade, C++ shim,
# manifest and engine library are all present and wired to the existing route.
use strict;
use warnings;
use Test::More;

my $root = "$ENV{'PWD'}/../..";
use FindBin;
$root = "$FindBin::Bin/../..";

sub slurp {
	my ($path) = @_;
	open my $fh, '<', $path or die "$path: $!\n";
	local $/;
	my $text = <$fh>;
	close $fh;
	return $text // '';
}

my $cmake = slurp("$root/app/src/main/cpp/CMakeLists.txt");
like($cmake, qr/JawnNativeUiJni\.cpp/, 'the JNI shim is built into libjawnaudio.so');

my $shim = slurp("$root/app/src/main/cpp/JawnNativeUiJni.cpp");
like($shim, qr/libjawn_ui\.so/, 'the shim dlopen()s libjawn_ui.so');
like($shim, qr/Java_com_jawnos_app_JawnNativeUi_nativeAttach/, 'it exports attach');
like($shim, qr/Java_com_jawnos_app_JawnNativeUi_nativeSetState/, 'it exports setState');
like($shim, qr/Java_com_jawnos_app_JawnNativeUi_nativePresent/, 'it exports present');
like($shim, qr/Java_com_jawnos_app_JawnNativeUi_nativePointer/, 'it exports pointer');

my $ui = slurp("$root/app/src/main/java/com/jawnos/app/JawnNativeUi.java");
like($ui, qr/loadLibrary\("jawnaudio"\)/, 'JawnNativeUi loads the shim');
like($ui, qr/nativeAttach/, 'and wraps attach');
like($ui, qr/nativePresent/, 'and wraps present');

my $activity = slurp("$root/app/src/main/java/com/jawnos/app/JawnNativeClockActivity.java");
like($activity, qr/SurfaceView/, 'the activity owns a SurfaceView');
like($activity, qr{/manager/clock/state}, 'it reads the existing clock state route');
like($activity, qr/JawnNativeUi\.attach/, 'it attaches the engine surface');
like($activity, qr/JawnNativeUi\.setState/, 'it applies the Manager state');
like($activity, qr/JawnNativeUi\.pointer/, 'and forwards touches');
like($activity, qr/CookieManager|reminting the session/, 'and remints a stale session');
like($activity, qr/hideSystemBars/, 'and hides the system bars');

my $manifest = slurp("$root/app/src/main/AndroidManifest.xml");
like($manifest, qr/android:name="\.app\.JawnNativeClockActivity"/,
	'the native Clock activity is declared');
like($manifest, qr/jawn_native_clock_label/, 'with its own label');
like(slurp("$root/app/src/main/res/values/strings.xml"), qr/jawn_native_clock_label/,
	'and the label string exists');

my $gradle = slurp("$root/app/build.gradle");
my ($version) = $gradle =~ /versionCode\s+(\d+)/;
ok(defined $version && $version >= 1544, 'the APK version moved past 1543');

done_testing();
