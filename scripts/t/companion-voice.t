#!/usr/bin/perl
# tests-for: app/src/main/java/com/jawnos/app/JawnCompanionOverlay.java app/src/main/java/com/jawnos/app/JawnChime.java
# covers:    the phone overlay's listening rules stay ring-only: a double tap
#            toggles the mic and puts any open bubble away without opening
#            one, and the bubble's cross dismisses the bubble without
#            stopping the listener. Static contract only; runtime is on-device.

use strict;
use warnings;

use FindBin;
use Test::More;
use File::Slurp qw(read_file);

my $root = "$FindBin::Bin/../..";
my $overlay = read_file("$root/app/src/main/java/com/jawnos/app/JawnCompanionOverlay.java");

my ($start) = $overlay =~ /(private static void startListening\(\).*?\n    \})/s;
ok(defined $start, 'the phone start-listening helper is readable');
unlike($start, qr/showBubble\(/, 'a double tap opens no speech bubble');
unlike($start, qr/paintBubble\(/, 'a double tap does not paint a bubble');
unlike($start, qr/Listening\\u2026/, 'a double tap opens no Listening status line');

my ($stop) = $overlay =~ /(private static void stopNativeListening\(\).*?\n    \})/s;
ok(defined $stop, 'the phone stop-listening helper is readable');
like($stop, qr/voiceConverse = false;/, 'stopping sets conversing down');

my ($close) = $overlay =~ /(bubbleClose\.setOnClickListener\(v -> \{.*?\n        \}\);)/s;
ok(defined $close, 'the bubble cross handler is readable');
like($close, qr/hideBubble\(\);/, 'the cross still hides the bubble');
unlike($close, qr/stopNativeListening\(\)/, 'the cross never stops the listener');

my ($hide) = $overlay =~ /(private static void hideBubble\(\).*?\n    \})/s;
ok(defined $hide, 'the bubble hide helper is readable');
unlike($hide, qr/voiceConverse = false;/, 'hiding the bubble leaves converse listening intact');

my ($label) = $overlay =~ /(private static void updateMicLabel\(\).*?\n    \})/s;
ok(defined $label, 'the mic label helper is readable');
like($label, qr/bubbleClose\.setContentDescription\("Dismiss"\)/,
	'the cross is always labelled as a dismiss, not a stop');

my ($tap) = $overlay =~ /(private static void tapFace\(\).*?\n    \})/s;
ok(defined $tap, 'the face tap handler is readable');
like($tap, qr/if \(now - lastTapAt < 320\)[\s\S]*?hideBubble\(\);[\s\S]*?stopNativeListening\(\);[\s\S]*?startListening\(\)/,
	'the double tap puts the bubble away and toggles listening');

# The phone is a listener in the house's voice arbitration too: double-tap
# listening claims the room, releases it on stop, and plays the same two-tone
# chime the watch and deck use.
like($overlay, qr/JawnChime\.wake\(app\)/, 'starting a listen plays the listening chime');
like($overlay, qr/JawnChime\.done\(app\)/, 'stopping plays the unlistening chime');
like($overlay, qr{/manager/sound/wake/claim}, 'the phone posts the claim route');
like($overlay, qr/&explicit=/, 'the phone claim is an explicit action');
like($overlay, qr/private static void claimPhone/, 'the claim helper exists');
like($overlay, qr/phoneListenStart\(\);/, 'a native listen starts the claim/chime');
like($overlay, qr/phoneListenStop\(\);/, 'a stop releases and chimes');
like($overlay, qr{voiceConverse = false;\n\s+phoneListenStop\(\);}, 'bye jawn releases the room');
my $chime = read_file("$root/app/src/main/java/com/jawnos/app/JawnChime.java");
like($chime, qr/LOW_HZ = 880\.0/, 'the low tone is A5');
like($chime, qr/HIGH_HZ = 1319\.0/, 'the high tone is E6');
like($chime, qr/LOW_MS = 95/, 'the low tone length matches the watch');
like($chime, qr/HIGH_MS = 65/, 'the high tone length matches the watch');
like($chime, qr/AudioTrack/, 'the chime plays on Android audio');

done_testing();
