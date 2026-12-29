#!/usr/bin/perl
# The compass's frame maths, from the app's side. Run: perl scripts/t/sensors.t
#
# app/src/test/java/com/jawnos/app/JawnSensorsTest.java is a plain JUnit class:
# it calls only JawnSensors's two pure helpers (displayAxes, wrapHeading), and
# the android constants it names are compile-time values. So this compiles the
# one source file and its test with javac and runs JUnitCore, in about a
# second, with no Gradle daemon, no device and no network.
# `./gradlew :app:testDebugUnitTest` runs the same class during a build.
#
# java and android.jar are both needed: the JVM verifies the whole class when
# it links it, so the stub types must be visible even though nothing calls one.
#
# Skips, rather than fails, when the JDK or the jars are not installed - this
# test must run on a machine that has never built the app.

use strict;
use warnings;
use File::Find ();
use File::Temp qw(tempdir);
use FindBin ();
use IPC::Open3 qw(open3);
use Symbol qw(gensym);
use Test::More;

my $repo = "$FindBin::Bin/../..";

sub which {
	my ($name) = @_;
	my @dirs = ($ENV{'JAVA_HOME'} ? "$ENV{'JAVA_HOME'}/bin" : (),
		split(/:/, $ENV{'PATH'} || ''));
	for my $dir (@dirs) {
		return "$dir/$name" if $dir && -x "$dir/$name";
	}
	return undef;
}

# The jars a build already fetched; a machine that never built has none.
sub jar_under {
	my ($root, $name) = @_;
	my @found;
	return undef unless $root && -d $root;
	File::Find::find({ no_chdir => 1, wanted => sub {
		push @found, $File::Find::name if -f $File::Find::name && m{(?:^|/)\Q$name\E-[\d.]+\.jar\z};
	} }, $root);
	return (sort @found)[-1];
}

sub sdk_dir {
	my $props = "$repo/local.properties";
	if (open(my $fh, '<', $props)) {
		while (<$fh>) { return $1 if /^\s*sdk\.dir\s*=\s*(.+?)\s*$/; }
	}
	return $ENV{'ANDROID_SDK_ROOT'} || $ENV{'ANDROID_HOME'};
}

sub android_jar {
	my $sdk = sdk_dir();
	return undef unless $sdk;
	my @plats = sort {
		($b =~ m{android-(\d+)/android\.jar\z})[0] <=> ($a =~ m{android-(\d+)/android\.jar\z})[0]
	} glob("$sdk/platforms/android-*/android.jar");
	return $plats[0];
}

sub run {
	my @cmd = @_;
	my $err = gensym;
	my $pid = open3(my $in, my $out, $err, @cmd);
	close $in;
	local $/;
	my $stdout = <$out> // '';
	my $stderr = <$err> // '';
	waitpid $pid, 0;
	return ($stdout . $stderr, $? >> 8);
}

my $javac = which('javac');
my $java = which('java');
my $android = android_jar();
my $junit = jar_under("$ENV{'HOME'}/.gradle/caches/modules-2/files-2.1/junit/junit", 'junit');
my $hamcrest = jar_under("$ENV{'HOME'}/.gradle/caches/modules-2/files-2.1/org.hamcrest/hamcrest-core", 'hamcrest-core');

plan skip_all => 'no javac/java on PATH (set JAVA_HOME)' unless $javac && $java;
plan skip_all => "no android.jar under " . (sdk_dir() || 'local.properties sdk.dir') unless $android;
plan skip_all => 'no junit/hamcrest in the Gradle cache (run a build once)' unless $junit && $hamcrest;

my $tmp = tempdir(CLEANUP => 1);
my $classesDir = "$tmp/classes";
my @sources = (
	"$repo/app/src/main/java/com/jawnos/app/JawnSensors.java",
	"$repo/app/src/main/java/com/jawnos/app/JawnSensorSpecs.java",
	"$repo/app/src/main/java/com/jawnos/app/JawnBridgeClients.java",
	"$repo/app/src/test/java/com/jawnos/app/JawnSensorsTest.java",
	"$repo/app/src/test/java/com/jawnos/app/JawnSensorSpecsTest.java",
	"$repo/app/src/main/java/com/jawnos/app/JawnWebUrl.java",
	"$repo/app/src/test/java/com/jawnos/app/JawnWebUrlTest.java",
	"$repo/app/src/main/java/com/jawnos/app/JawnUpdateChannel.java",
	"$repo/app/src/test/java/com/jawnos/app/JawnUpdateChannelTest.java",
	"$repo/app/src/test/java/com/jawnos/app/JawnBridgeClientsTest.java",
	"$repo/app/src/main/java/com/jawnos/app/JawnActivityBurst.java",
	"$repo/app/src/test/java/com/jawnos/app/JawnActivityBurstTest.java",
	"$repo/app/src/main/java/com/jawnos/app/JawnAccessibilityWindows.java",
	"$repo/app/src/test/java/com/jawnos/app/JawnAccessibilityWindowsTest.java",
	"$repo/app/src/main/java/com/jawnos/app/JawnChirpWav.java",
	"$repo/app/src/test/java/com/jawnos/app/JawnChirpWavTest.java",
	"$repo/app/src/main/java/com/jawnos/app/JawnImeFields.java",
	"$repo/app/src/test/java/com/jawnos/app/JawnImeFieldsTest.java",
	"$repo/app/src/main/java/com/jawnos/app/JawnCompanionBubble.java",
	"$repo/app/src/test/java/com/jawnos/app/JawnCompanionBubbleTest.java",
	"$repo/app/src/main/java/com/jawnos/app/JawnChirpFrame.java",
	"$repo/app/src/test/java/com/jawnos/app/JawnChirpFrameTest.java",
	"$repo/app/src/main/java/com/jawnos/app/JawnChirpSlots.java",
	"$repo/app/src/test/java/com/jawnos/app/JawnChirpSlotsTest.java",
	"$repo/app/src/main/java/com/jawnos/app/JawnThejawn.java",
	"$repo/app/src/test/java/com/jawnos/app/JawnThejawnTest.java",
	"$repo/app/src/main/java/com/jawnos/app/JawnMms.java",
	"$repo/app/src/test/java/com/jawnos/app/JawnMmsTest.java",
	"$repo/app/src/main/java/com/jawnos/app/JawnPointerMath.java",
	"$repo/app/src/test/java/com/jawnos/app/JawnPointerMathTest.java",
	"$repo/app/src/main/java/com/jawnos/app/JawnWebIntent.java",
	"$repo/app/src/test/java/com/jawnos/app/JawnWebIntentTest.java",
	"$repo/app/src/main/java/com/jawnos/app/JawnWebEnginePref.java",
	"$repo/app/src/test/java/com/jawnos/app/JawnWebEnginePrefTest.java",
	"$repo/app/src/main/java/com/jawnos/app/JawnNotificationMedia.java",
	"$repo/app/src/test/java/com/jawnos/app/JawnNotificationMediaTest.java",
	"$repo/app/src/main/java/com/jawnos/app/JawnSecureSettings.java",
	"$repo/app/src/test/java/com/jawnos/app/JawnSecureSettingsTest.java",
);
my @classes = qw(com.jawnos.app.JawnSensorsTest com.jawnos.app.JawnSensorSpecsTest com.jawnos.app.JawnWebUrlTest com.jawnos.app.JawnUpdateChannelTest
	com.jawnos.app.JawnBridgeClientsTest com.jawnos.app.JawnActivityBurstTest
	com.jawnos.app.JawnAccessibilityWindowsTest com.jawnos.app.JawnChirpWavTest
	com.jawnos.app.JawnImeFieldsTest com.jawnos.app.JawnChirpFrameTest
	com.jawnos.app.JawnCompanionBubbleTest
	com.jawnos.app.JawnChirpSlotsTest com.jawnos.app.JawnThejawnTest com.jawnos.app.JawnMmsTest
	com.jawnos.app.JawnWebIntentTest com.jawnos.app.JawnNotificationMediaTest
	com.jawnos.app.JawnSecureSettingsTest com.jawnos.app.JawnWebEnginePrefTest);
my $classpath = join(':', $android, $junit, $hamcrest);

my ($out, $rc) = run($javac, '-nowarn', '-d', $classesDir, '-cp', $classpath, @sources);
ok($rc == 0, 'the sensor classes and their tests compile') or diag($out);

SKIP: {
	skip 'compilation failed', 2 unless $rc == 0;
	($out, $rc) = run($java, '-cp', join(':', $classesDir, $classpath),
		'org.junit.runner.JUnitCore', @classes);
	ok($rc == 0, 'the sensor tests are green') or diag($out);
	like($out, qr{^OK \(\d+ tests?\)}m, 'JUnit ran every case') or diag($out);
}

done_testing();
