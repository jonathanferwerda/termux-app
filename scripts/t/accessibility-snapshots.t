#!/usr/bin/perl
# The snapshot sequence the house reads a scroll from. Run: perl scripts/t/accessibility-snapshots.t
#
# The storage side needs a Context and SharedPreferences, so this reads the
# contract in the source instead: the service returns every stored snapshot
# oldest first, bounded in count and in text, and the bridge dispatches the new
# method while keeping the one-snapshot call.
use strict;
use warnings;
use FindBin;
use Test::More;

my $repo = "$FindBin::Bin/../..";
sub slurp {
	my ($path) = @_;
	open my $fh, '<', $path or die "$path: $!";
	local $/;
	return <$fh>;
}

my $service = slurp("$repo/app/src/main/java/com/jawnos/app/JawnAccessibilityService.java");
my $device = slurp("$repo/app/src/main/java/com/jawnos/app/DeviceService.java");

like($service, qr/public static JSONObject snapshots\(Context context/,
	'the service answers a sequence, not only the newest frame');
like($service, qr/Collections\.sort\(picked, new Comparator<JSONObject>/,
	'the sequence is ordered by capture time');
like($service, qr/int start = Math\.max\(0, picked\.size\(\) - limit\)/,
	'only the newest limit frames are sent');
like($service, qr/text\.length\(\) > 8000/,
	'each viewport text is capped before it crosses the bridge');
like($service, qr/!wantPkg\.isEmpty\(\) && !wantPkg\.equals/,
	'package and mode still select what is read');

like($device, qr/"accessibility\.snapshots"\.equals\(method\)/,
	'the bridge dispatches the sequence call');
like($device, qr/"accessibility\.snapshot"\.equals\(method\)/,
	'the one-snapshot call is still there for a house that asks for it');

done_testing();
