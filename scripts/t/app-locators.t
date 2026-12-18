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

    public void paint() {
        startWidget();
    }

    public void paint(boolean again) {
        if (again) { paint(); }
    }
}
JAVA
close $fh;

make_path("$root/app/src/test/java/com/example");
open($fh, '>', "$root/app/src/test/java/com/example/WidgetServiceTest.java") or die $!;
print $fh <<'JAVA';
package com.example;

public class WidgetServiceTest {
    /** The heading wraps past north. */
    public void headingWraps() {
        int value = 361;
    }
}
JAVA
close $fh;

open($fh, '>', "$root/app/src/main/cpp/widget_jni.cpp") or die $!;
print $fh <<'CPP';
#include <jni.h>

static bool g_widget_ready = false;

#define WIDGET_MAX_RETRIES \
    5

static long widget_poll_count() {
    return 42;
}

extern "C" JNIEXPORT long JNICALL
Java_com_example_WidgetService_nativeStart(JNIEnv *env, jclass clazz) {
    return widget_poll_count();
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

# A committed tree: --if-due fingerprints the tracked source blobs at HEAD, so
# the tests exercise the same path a real checkout takes.
sub commit_all {
	my ($msg) = @_;
	system('git', '-C', $root, 'add', '-A') == 0 or die "git add ($msg) failed";
	system('git', '-C', $root, '-c', 'user.email=test\@example.com', '-c', 'user.name=Test',
		'commit', '-qm', $msg) == 0 or die "git commit ($msg) failed";
}
commit_all('fixture');

sub run {
	my (@cmd) = @_;
	my $out = '';
	open(my $pfh, '-|', @cmd) or die "cannot run @cmd: $!";
	local $/;
	$out = <$pfh> // '';
	close $pfh;
	return ($out, $? >> 8);
}

# Like run(), but keeps stdout (the JSON line) apart from stderr (the progress
# lines), so a test can prove a skip did not walk the trees.
my $run_seq = 0;
sub run_split {
	my (@cmd) = @_;
	my $errfile = "$tmp/stderr." . ++$run_seq;
	my $pid = open(my $fh, '-|');
	die "cannot fork for @cmd: $!" unless defined $pid;
	if (!$pid) {
		open(STDERR, '>', $errfile) or exit 127;
		exec(@cmd);
		exit 127;
	}
	local $/;
	my $out = <$fh> // '';
	close $fh;
	my $code = $? >> 8;
	my $errout = '';
	if (open(my $eh, '<', $errfile)) {
		local $/;
		$errout = <$eh> // '';
		close $eh;
	}
	unlink $errfile;
	return ($out, $errout, $code);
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

($out, $rc) = run($^X, $where, '--root', $root, 'Java_com_example_WidgetService_nativeStart');
like($out, qr/function\tJava_com_example_WidgetService_nativeStart\t/, 'split-signature JNI definition resolves by full name');

($out, $rc) = run($^X, $where, '--root', $root, '--terse', 'nativeStart');
like($out, qr{widget_jni\.cpp:}, 'JNI short name aliases to the same declaration');

($out, $rc) = run($^X, $where, '--root', $root, '--outline', 'app/src/main/cpp/widget_jni.cpp');
like($out, qr/define\t\d+-\d+\tWIDGET_MAX_RETRIES/, 'outline includes #define names');

($out, $rc) = run($^X, $where, '--root', $root, '--repos');
unlike($out, qr/\.\./, '--repos prints canonical paths (no /../)');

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

# --- the where_calls ledger ---------------------------------------------------
{
	my $logdb = "$tmp/where.db";
	local $ENV{'JAWNOS_WHERE_DB'} = $logdb;
	require DBI;
	my $dbh = DBI->connect("dbi:SQLite:dbname=$logdb", '', '', { RaiseError => 1, AutoCommit => 1 });
	$dbh->do('create table where_calls (uuid text, machine text, minute text, name text, hit int, hits int, ost int, server_time int, context text)');
	$dbh->disconnect;

	($out, $rc) = run($^X, $where, '--root', $root, '--terse', 'WidgetService');
	is($rc, 0, 'logged lookup still exits 0');
	$dbh = DBI->connect("dbi:SQLite:dbname=$logdb", '', '', { RaiseError => 1, AutoCommit => 1 });
	my $row = $dbh->selectrow_hashref('select name, hit, hits, context from where_calls order by server_time desc limit 1');
	ok($row && $row->{'name'} eq 'WidgetService' && $row->{'hit'} == 1 && $row->{'hits'} >= 1,
		'a hit is recorded in where_calls');
	like($row->{'context'}, qr/"mode":"name"/, 'ledger context records the lookup mode');

	($out, $rc) = run($^X, $where, '--root', $root, '--no-log', 'WidgetService');
	my ($n) = $dbh->selectrow_array('select count(*) from where_calls');
	is($n, 1, '--no-log skips the ledger row');
	$dbh->disconnect;
}

# --- code_index.pl with the fake embedder -------------------------------------

my $db = "$tmp/run/code_index.db";
my $index = "$scripts/code_index.pl";
my $json = JSON::PP->new;

($out, $rc) = run($^X, $index, '--root', $root, '--db', $db, '--build', '--fake-embed');
is($rc, 0, 'fake build exits 0');
my $built = eval { $json->decode($out) };
ok($built && $built->{'ok'} && $built->{'fake'}, 'fake build reports ok/fake');
ok($built && $built->{'count'} >= 3, 'fake build indexes class + methods + cpp');

# A test source is searchable by name but is not in the semantic index: its
# copies of the task's words were outranking the production code.
{
	require DBI;
	my $dbh = DBI->connect("dbi:SQLite:dbname=$db", '', '', { RaiseError => 1, ReadOnly => 1 });
	my ($tests) = $dbh->selectrow_array("select count(*) from chunk where path like '%/src/test/%'");
	$dbh->disconnect;
	is($tests, 0, 'a test source is not in the semantic index');

	($out, $rc) = run($^X, $where, '--root', $root, 'WidgetServiceTest');
	like($out, qr/class\tWidgetServiceTest\t/, 'the locator still finds a test by name');

	open(my $efh, '>>', "$root/app/src/test/java/com/example/WidgetServiceTest.java") or die $!;
	print $efh "\n// touched\n";
	close $efh;
	($out, $rc) = run($^X, $index, '--root', $root, '--db', $db, '--build', '--fake-embed', '--if-due');
	my $test_due = eval { $json->decode($out) };
	ok($test_due && $test_due->{'skipped'}, 'editing a test does not make the index due');
}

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

# A line inserted above a symbol is not a change to that symbol: the header in
# the embedded text carries no line numbers, so the chunk hash (and its vector)
# survives the shift. The overloaded `paint` re-keys its id (paint:NN) and is
# matched by text instead. Before this, one inserted line re-embedded every
# symbol below it in the file.
{
	my $java = "$root/app/src/main/java/com/example/WidgetService.java";
	my $src = do { open(my $fh, '<', $java) or die $!; local $/; <$fh> };
	open(my $fh, '>', $java) or die $!;
	print $fh "\n" . $src;
	close $fh;

	($out, $rc) = run($^X, $index, '--root', $root, '--db', $db, '--build', '--fake-embed');
	my $shifted = eval { $json->decode($out) };
	is($shifted && $shifted->{'embedded'}, 0,
		'a line inserted above the symbols re-embeds nothing');
}

# An uncommitted edit must defeat --if-due (the fingerprint covers status).
{
	# Edit inside a method body, so a chunk's text really changes (a comment
	# appended after the class's closing brace is in no chunk at all).
	my $src = do { open(my $rhasfh, '<', "$root/app/src/main/java/com/example/WidgetService.java") or die $!; local $/; <$rhasfh> };
	$src =~ s/5000L/6000L/ or die "probe edit did not apply";
	open(my $afh, '>', "$root/app/src/main/java/com/example/WidgetService.java") or die $!;
	print $afh $src;
	close $afh;
	($out, $rc) = run($^X, $index, '--root', $root, '--db', $db, '--build', '--fake-embed', '--if-due');
	my $dirty = eval { $json->decode($out) };
	ok($dirty && !$dirty->{'skipped'}, 'a dirty tree is not skipped by --if-due');
	ok($dirty && ($dirty->{'embedded'} // 0) >= 1, 'the dirty chunk is re-embedded');
}

# app_build bumps app/build.gradle before this refresh; that file holds no
# chunk. The bump must not defeat --if-due, or every APK build walks three
# repos and rewrites the whole table for nothing.
{
	commit_all('dirty edit');
	($out, $rc) = run($^X, $index, '--root', $root, '--db', $db, '--build', '--fake-embed');
	ok(eval { $json->decode($out) }->{'ok'}, 'a build at the new commit records its fingerprint');

	open($fh, '>', "$root/app/build.gradle") or die $!;
	print $fh "android {\n    defaultConfig {\n        versionCode 2\n        versionName \"1.0.1\"\n    }\n}\n";
	close $fh;

	my ($sout, $serr, $src) = run_split($^X, $index, '--root', $root, '--db', $db, '--build', '--fake-embed', '--if-due');
	my $bump = eval { $json->decode($sout) };
	ok($bump && $bump->{'skipped'}, 'an unindexed file (the version bump) does not defeat --if-due');
	unlike($serr, qr/collecting chunks/, 'a skip does not walk the trees');

	commit_all('bump the version');
	($sout, $serr, $src) = run_split($^X, $index, '--root', $root, '--db', $db, '--build', '--fake-embed', '--if-due');
	$bump = eval { $json->decode($sout) };
	ok($bump && $bump->{'skipped'}, 'a commit that only bumps app/build.gradle does not force a rebuild');
}

# The walk reads source files git ignores (outside build/), so the fingerprint
# must hash those too or a change to one would never refresh the index.
{
	make_path("$root/ignored");
	open($fh, '>', "$root/.gitignore") or die $!;
	print $fh "ignored/\n";
	close $fh;
	open($fh, '>', "$root/ignored/Helper.java") or die $!;
	print $fh "package com.example;\n\npublic class Helper {\n    public void hidden() {\n    }\n}\n";
	close $fh;
	commit_all('ignore a source directory');
	($out, $rc) = run($^X, $index, '--root', $root, '--db', $db, '--build', '--fake-embed');
	ok(eval { $json->decode($out) }->{'ok'}, 'a build indexes an ignored source file and records the fingerprint');

	open($fh, '>', "$root/ignored/Helper.java") or die $!;
	print $fh "package com.example;\n\npublic class Helper {\n    public void hidden() {\n        int changed = 1;\n    }\n}\n";
	close $fh;
	my ($sout, $serr, $src) = run_split($^X, $index, '--root', $root, '--db', $db, '--build', '--fake-embed', '--if-due');
	my $ignored = eval { $json->decode($sout) };
	ok($ignored && !$ignored->{'skipped'}, 'an ignored source file is fingerprinted');
	ok($ignored && ($ignored->{'embedded'} // 0) >= 1, 'its changed chunk is re-embedded');
}

# An index built before the header changed shape hashed its text with the line
# numbers in it. The chunker publishes that legacy hash too, so the first build
# after the change reuses every vector instead of re-embedding the whole tree.
{
	unshift @INC, $scripts;
	require AppLocators;
	require DBI;

	my (%legacy, $lined);
	for my $rel (qw(
		app/src/main/java/com/example/WidgetService.java
		app/src/main/cpp/widget_jni.cpp
	)) {
		my $text = do { open(my $fh, '<', "$root/$rel") or die $!; local $/; <$fh> };
		for my $c (@{ AppLocators::chunk_file("termux-app/$rel", $text) }) {
			$lined = 1 if $c->{'text'} =~ /\A[^\n]*:\d+-\d+ /;
			$legacy{ $c->{'id'} } = $c->{'legacy_hash'};
		}
	}
	ok(!$lined, 'the embedded text names the symbol without line numbers');

	my $dbh = DBI->connect("dbi:SQLite:dbname=$db", '', '', { RaiseError => 1, AutoCommit => 1 });
	my $upd = $dbh->prepare('update chunk set text_hash = ? where id = ?');
	for my $id (keys %legacy) { $upd->execute($legacy{$id}, $id) }
	$dbh->disconnect;

	($out, $rc) = run($^X, $index, '--root', $root, '--db', $db, '--build', '--fake-embed');
	my $old = eval { $json->decode($out) };
	is($old && $old->{'embedded'}, 0,
		'a pre-fix index (line-number hashes) is reused, not re-embedded');
}

# A primary termux-app checkout beside termux-api shares the container index.
make_path("$tmp/termux-api");
($out, $rc) = run($^X, $index, '--root', $root, '--report');
$report = eval { $json->decode($out) };
is($report && $report->{'path'}, $db, 'primary checkout uses the container-wide index path');

SKIP: {
	skip 'real embedding model (set APP_LOCATORS_REAL_EMBED=1)', 1
		unless $ENV{'APP_LOCATORS_REAL_EMBED'};
	my $rdb = "$tmp/run/code_index_real.db";
	my ($rout, $rrc) = run($^X, $index, '--root', $root, '--db', $rdb, '--build');
	is($rrc, 0, 'real-model build exits 0');
}

# A pure miss answers from the index in the same lookup, not with a command to
# run next: that is the whole point of having it available to the agent.
{
	make_path("$tmp/termux-api");
	my @base = ($^X, $where, '--root', $root);
	($out, $rc) = run(@base, 'pause before trying again');
	is($rc, 0, 'a pure miss exits 0 when the semantic index answers') or diag($out);
	like($out, qr/^  semantic\t/m, 'the block is labelled semantic');
	like($out, qr/WidgetService\.java:\d+-\d+/, 'and names the ranked symbol');

	($out, $rc) = run(@base, '--no-semantic', 'pause before trying again');
	is($rc, 1, '--no-semantic keeps a pure miss a miss');
	unlike($out, qr/ranked by meaning/, 'and runs no query');
}

# The quality bench runs the shipped query path and reports both ranks, so
# "is the data good" is measured rather than asserted from taste.
{
	($out, $rc) = run($^X, "$scripts/code_index_bench.pl", '--root', $root, '--db', $db,
		'--limit', 5, '--json', '--min-file-top5', 0);
	my $bench = eval { $json->decode($out) };
	ok($bench && ($bench->{'queries'} // 0) >= 1, 'the bench runs its gold set');
	ok($bench && ref $bench->{'results'} eq 'ARRAY'
		&& @{ $bench->{'results'} } == $bench->{'queries'},
		'one result per query, each with its symbol and file rank');
}

done_testing();
