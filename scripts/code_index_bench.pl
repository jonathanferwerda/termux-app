#!/usr/bin/perl

# Rank a gold set of task-shaped asks against the app's semantic index, so
# "does this give the coding agent good data" is a number instead of an opinion.
#
#   perl scripts/code_index_bench.pl [--db PATH] [--root DIR] [--limit N]
#                                    [--json] [--min-file-top5 PCT]
#
# Each query is the shape an agent sends - a sentence about what the code does,
# never a symbol name - and the case names the file and symbol that answer it. A
# file hit is that file among the top N matches (default 8, the tool's own
# default); a symbol hit is the exact declaration. The file rank is the one that
# matters first - the agent gets a path and a range to read - and the symbol rank
# says whether the index can also name the method. The bench asks the shipped
# `scripts/code_index.pl --query`, so it measures the real chunker, hybrid score
# and model, and needs the live index and its embedder.
#
# It prints both ranks and the top match for every query, then the counts.
# Exits 1 when the file top-5 share falls below --min-file-top5 (default 70%,
# or a query cannot run (no index, or no embedder), so a landing check or a cron
# can gate on it. Raise the floor as the index improves; a drop is a regression.
#
# The gold set lives in this file, chosen from the app's own history: each is a
# thing that really shipped, worded as a person would ask it. Change one only
# when the code it names has moved or gone, and re-run the bench before and after.

use strict;
use warnings;
use utf8;

use FindBin ();
use Getopt::Long qw(GetOptions);
use JSON::PP ();

my ($db, $root, $limit, $json_out, $min_file_top5);
$limit = 8;
$min_file_top5 = 70;
GetOptions(
	'db=s'            => \$db,
	'root=s'          => \$root,
	'limit=i'         => \$limit,
	'json'            => \$json_out,
	'min-file-top5=i' => \$min_file_top5,
	'help|h'          => sub { print usage(); exit 0 },
) or exit 2;
$limit = 1 if $limit < 1;
$limit = 20 if $limit > 20;

my $APP = 'termux-app/app/src/main/java/com/jawnos/app';
my @GOLD = (
	{ want => 'liftClearOfFocusedRow', path => "$APP/JawnCompanionOverlay.java",
	  q => "move the companion up so the keyboard's focused row is not covered" },
	{ want => 'delayFor', path => "$APP/JawnTailnetService.java",
	  q => 'how long to wait before the tailnet connection is retried' },
	{ want => 'circleClassify', path => "$APP/JawnCompanionOverlay.java",
	  q => 'work out what shape the person drew on the screen' },
	{ want => 'wrapHeading', path => "$APP/JawnSensors.java",
	  q => 'keep the compass heading between 0 and 360 after it crosses north' },
	{ want => 'fieldMetaJson', path => "$APP/JawnImeService.java",
	  q => 'the keyboard tells the page that an address bar is focused' },
	{ want => 'onScreenCall', path => "$APP/JawnCallScreeningService.java",
	  q => 'decide whether an incoming phone call should be screened' },
	{ want => 'displayAxes', path => "$APP/JawnSensors.java",
	  q => "turn the phone's raw sensor axes into a readable heading" },
	{ want => 'startListen', path => "$APP/JawnChirpService.java",
	  q => 'start hearing an ultrasound chirp from a nearby phone' },
);

sub usage {
	return "usage: perl scripts/code_index_bench.pl [--db PATH] [--root DIR] [--limit N]\n"
		. "                                         [--json] [--min-file-top5 PCT]\n";
}

my $script = "$FindBin::Bin/code_index.pl";
my $json = JSON::PP->new->canonical;

sub ask {
	my ($text) = @_;
	my @args = ($^X, $script, '--query', $text, '--limit', $limit, '--json');
	push @args, ('--db', $db) if defined $db && length $db;
	push @args, ('--root', $root) if defined $root && length $root;
	my $out = '';
	my $ok = eval {
		if (open(my $fh, '-|', @args)) {
			local $/;
			$out = <$fh> // '';
			close $fh;
		}
		1;
	};
	unless ($ok && length $out) {
		return { error => 'could not run ' . $script };
	}
	my $decoded = eval { $json->decode($out) };
	unless (ref $decoded eq 'HASH' && $decoded->{'ok'}) {
		return { error => (ref $decoded eq 'HASH' ? ($decoded->{'error'} // 'query failed') : 'query returned no JSON') };
	}
	return { matches => $decoded->{'matches'} || [] };
}

my @results;
my %count = (symbol => { top1 => 0, top3 => 0, top5 => 0 }, file => { top1 => 0, top3 => 0, top5 => 0 });
my $errors = 0;
for my $case (@GOLD) {
	my $got = ask($case->{'q'});
	if ($got->{'error'}) {
		$errors++;
		push @results, { q => $case->{'q'}, want => $case->{'want'}, path => $case->{'path'},
			symbol_rank => 0, file_rank => 0, top => '', top_path => '',
			error => $got->{'error'} };
		next;
	}
	my @m = @{ $got->{'matches'} };
	my ($sym_rank, $file_rank) = (0, 0);
	for my $i (0 .. $#m) {
		my $name = ($m[$i]{'name'} // '');
		$name =~ s/~\d+\z//;
		if (!$sym_rank && $name eq $case->{'want'}) { $sym_rank = $i + 1; }
		if (!$file_rank && ($m[$i]{'path'} // '') eq $case->{'path'}) { $file_rank = $i + 1; }
		last if $sym_rank && $file_rank;
	}
	for my $kind ('symbol', 'file') {
		my $rank = $kind eq 'symbol' ? $sym_rank : $file_rank;
		$count{$kind}{'top1'}++ if $rank == 1;
		$count{$kind}{'top3'}++ if $rank && $rank <= 3;
		$count{$kind}{'top5'}++ if $rank && $rank <= 5;
	}
	push @results, {
		q => $case->{'q'}, want => $case->{'want'}, path => $case->{'path'},
		symbol_rank => $sym_rank, file_rank => $file_rank,
		top => ($m[0]{'name'} // ''), top_path => ($m[0]{'path'} // ''),
	};
}

my $n = scalar @GOLD;
my $pct_file_top5 = $n ? int(100 * $count{'file'}{'top5'} / $n) : 0;
my $ok = (!$errors && $pct_file_top5 >= $min_file_top5) ? 1 : 0;

if ($json_out) {
	print $json->encode({
		ok => $ok, queries => $n, limit => $limit,
		symbol => $count{'symbol'}, file => $count{'file'},
		percent_file_top5 => $pct_file_top5, min_file_top5 => $min_file_top5,
		errors => $errors, results => \@results,
	}), "\n";
	exit($ok ? 0 : 1);
}

printf "semantic gold set: %d queries, top %d\n", $n, $limit;
printf "  %-2s %-26s %-6s %-5s %s\n", '#', 'expected', 'symbol', 'file', 'top match';
my $i = 0;
for my $r (@results) {
	$i++;
	printf "  %-2d %-26s %-6s %-5s %s%s\n", $i, $r->{'want'},
		($r->{'symbol_rank'} ? $r->{'symbol_rank'} : 'miss'),
		($r->{'file_rank'} ? $r->{'file_rank'} : 'miss'),
		($r->{'error'} ? 'ERROR: ' . $r->{'error'} : $r->{'top'});
}
printf "  symbol  top-1 %d/%d  top-3 %d/%d  top-5 %d/%d\n",
	$count{'symbol'}{'top1'}, $n, $count{'symbol'}{'top3'}, $n, $count{'symbol'}{'top5'}, $n;
printf "  file    top-1 %d/%d  top-3 %d/%d  top-5 %d/%d  (%d%% top-5, floor %d%%)\n",
	$count{'file'}{'top1'}, $n, $count{'file'}{'top3'}, $n, $count{'file'}{'top5'}, $n,
	$pct_file_top5, $min_file_top5;
exit($ok ? 0 : 1);
