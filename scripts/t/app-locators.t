#!/usr/bin/perl
# Tests for scripts/where.pl + scripts/code_index.pl (the Android locators).
# Run: perl scripts/t/app-locators.t
# Offline: the index is built with --fake-embed (deterministic vectors), so no
# Ollama server is needed. One test (real model) is skipped unless
# APP_LOCATORS_REAL_EMBED=1, because a cold model load is slow.

use strict;
use warnings;

use File::Path qw(make_path);
use File::Temp qw(tempdir);
use FindBin ();
use JSON::PP ();
use Test::More;

my $scripts = "$FindBin::Bin/..";
my $tmp = tempdir(CLEANUP => 1);
my $root = "$tmp/termux-app";
# A git checkout, so find_repos names it termux-app (a plain tree is "root").
system('git', 'init', '-q', $root) == 0 or die "git init fixture failed";

make_path("$root/app/src/main/java/com/example");
make_path("$root/app/src/main/cpp");
make_path("$root/app/src/main");

open(my $fh, '>', "$root/app/src/main/java/com/example/WidgetService.java") or die $!;
print $fh <<'JAVA';
package com.example;

/** Supervises the widget retry ladder with backoff. */
public class WidgetService {
    /** How long to wait before the next retry attempt. */
    public long retryDelay() {
        return 5000L;
    }

    public void startWidget() {
        retryDelay();
    }
}
JAVA
close $fh;

open($fh, '>', "$root/app/src/main/cpp/widget_jni.cpp") or die $!;
print $fh <<'CPP';
#include <jni.h>

static bool g_widget_ready = false;

static long widget_poll_count() {
    return 42;
}
CPP
close $fh;

open($fh, '>', "$root/app/src/main/AndroidManifest.xml") or die $!;
print $fh <<'XML';
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <application>
        <service android:name=".WidgetService" android:exported="false" />
        <activity android:name="com.example.WidgetActivity" />
    </application>
</manifest>
XML
close $fh;

open($fh, '>', "$root/JAWNOS.md") or die $!;
print $fh "# Deltas\n\n- WidgetService gained a retry ladder (build 1).\n";
close $fh;

sub run {
	my (@cmd) = @_;
	my $out = '';
	open(my $pfh, '-|', @cmd) or die "cannot run @cmd: $!";
	local $/;
	$out = <$pfh> // '';
	close $pfh;
	return ($out, $? >> 8);
}

my $where = "$scripts/where.pl";

my ($out, $rc) = run($^X, $where, '--root', $root, 'WidgetService');
like($out, qr/class\tWidgetService\ttermux-app\/app\/src\/main\/java\/com\/example\/WidgetService\.java:4\b/,
	'class lookup prints kind, name, file:line');
is($rc, 0, 'class lookup exits 0');

($out, $rc) = run($^X, $where, '--root', $root, 'com.example.WidgetService');
like($out, qr/WidgetService\.java:4\b/, 'fully-qualified lookup resolves');

($out, $rc) = run($^X, $where, '--root', $root, '--terse', 'retryDelay');
like($out, qr{termux-app/app/src/main/java/com/example/WidgetService\.java:6\n?\z},
	'method lookup with --terse prints only the location');

($out, $rc) = run($^X, $where, '--root', $root, 'widget_poll_count');
like($out, qr/function\twidget_poll_count\t/, 'C++ function lookup');

($out, $rc) = run($^X, $where, '--root', $root, 'WidgetActivity');
like($out, qr/manifest\tcom\.example\.WidgetActivity\t/, 'manifest component lookup (activity not in tree)');

($out, $rc) = run($^X, $where, '--root', $root, 'WidgetService.java');
like($out, qr/file\tWidgetService\.java\t/, 'bare filename lookup');

($out, $rc) = run($^X, $where, '--root', $root, '--outline', 'app/src/main/java/com/example/WidgetService.java');
like($out, qr/method\t6-8\tretryDelay/, 'outline lists declarations with ranges');

($out, $rc) = run($^X, $where, '--root', $root, 'WidgetServic');
is($rc, 1, 'a typo exits 1');
like($out, qr/near\tWidgetService\t/, 'a typo prints a near line');

($out, $rc) = run($^X, $where, '--root', $root, 'NoSuchSymbolAnywhere');
is($rc, 1, 'a pure miss exits 1');
like($out, qr/semantic\t/, 'a pure miss points at the semantic index');

# --- code_index.pl with the fake embedder -------------------------------------

my $db = "$tmp/run/code_index.db";
my $index = "$scripts/code_index.pl";
my $json = JSON::PP->new;

($out, $rc) = run($^X, $index, '--root', $root, '--db', $db, '--build', '--fake-embed');
is($rc, 0, 'fake build exits 0');
my $built = eval { $json->decode($out) };
ok($built && $built->{'ok'} && $built->{'fake'}, 'fake build reports ok/fake');
ok($built && $built->{'count'} >= 3, 'fake build indexes class + methods + cpp');

($out, $rc) = run($^X, $index, '--root', $root, '--db', $db, '--report');
my $report = eval { $json->decode($out) };
ok($report && $report->{'ok'} && $report->{'fts_table'} && !$report->{'stale'},
	'report: ok, FTS present, not stale');

($out, $rc) = run($^X, $index, '--root', $root, '--db', $db, '--query', 'widget retry ladder backoff', '--json');
my $found = eval { $json->decode($out) };
ok($found && $found->{'ok'} && $found->{'fake'}, 'fake query runs without the flag and says fake');
ok($found && @{ $found->{'matches'} || [] }
	&& ($found->{'matches'}[0]{'path'} =~ /WidgetService/,
		), 'semantic-fake query ranks WidgetService first');

($out, $rc) = run($^X, $index, '--root', $root, '--db', $db, '--build', '--fake-embed', '--if-due');
my $due = eval { $json->decode($out) };
ok($due && $due->{'skipped'}, 'if-due skips an unchanged tree');

($out, $rc) = run($^X, $index, '--root', $root, '--db', $db, '--build', '--fake-embed');
my $again = eval { $json->decode($out) };
is($again && $again->{'embedded'}, 0, 'an unchanged rebuild embeds nothing');

SKIP: {
	skip 'real embedding model (set APP_LOCATORS_REAL_EMBED=1)', 1
		unless $ENV{'APP_LOCATORS_REAL_EMBED'};
	my $rdb = "$tmp/run/code_index_real.db";
	my ($rout, $rrc) = run($^X, $index, '--root', $root, '--db', $rdb, '--build');
	is($rrc, 0, 'real-model build exits 0');
}

done_testing();
