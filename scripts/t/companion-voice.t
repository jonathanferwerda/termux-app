#!/usr/bin/perl
# tests-for: app/src/main/java/com/jawnos/app/JawnCompanionOverlay.java app/src/main/java/com/jawnos/app/JawnWakeWord.java app/src/main/java/com/jawnos/app/JawnWakeService.java app/src/main/java/com/jawnos/app/JawnWakeReceiver.java app/src/main/cpp/JawnWakeWordJni.cpp app/src/main/cpp/CMakeLists.txt app/src/main/AndroidManifest.xml app/build.gradle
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

# The listening ring: Active mode pulses it, Calm and Idle keep it solid,
# and understanding turns it green until the answer settles.
like($overlay, qr{private static String companionStatus = "active"}, 'the phone ring tracks the companion status');
like($overlay, qr{setCompanionStatus}, 'a status helper updates the ring');
like($overlay, qr{void setActive\(boolean on\)}, 'the listening view takes the Active flag');
like($overlay, qr{active \? keyFrame\(elapsed / dur, 0\.4f, 1\.0f\) : 1\.0f}, 'only Active mode animates the phone ring');
like($overlay, qr{understood \? 0xFF35D461}, 'understanding turns the phone ring green');
like($overlay, qr{setListeningUnderstood\(true\)}, 'the final phrase keeps a green ring while he understands');
like($overlay, qr{if \(!listeningUnderstood\) \{ hideListeningRing\(\); \}}, 'the recognizer stop keeps the understood ring');
like($overlay, qr{private static void setListeningUnderstood\(boolean on\)}, 'the understood helper exists');
my ($result) = $overlay =~ /(private static void onSpeechResult\(String text\).*?\n    \})/s;
ok(defined $result, 'the speech result handler is readable');
like($result, qr/setListeningUnderstood\(true\)/, 'a final phrase marks understanding');
unlike($result, qr/\n        hideListeningRing\(\);\n        updateMicLabel\(\);\n        String said/,
	'the final phrase does not hide the ring before the green beat');

my ($stop) = $overlay =~ /(private static void stopNativeListening\(\).*?\n    \})/s;
ok(defined $stop, 'the phone stop-listening helper is readable');
like($stop, qr/voiceConverse = false;/, 'stopping sets conversing down');

my ($close) = $overlay =~ /(bubbleClose\.setOnClickListener\(v -> \{.*?\n        \}\);)/s;
ok(defined $close, 'the bubble cross handler is readable');
like($close, qr/hideBubble\(\);/, 'the cross still hides the bubble');
unlike($close, qr/stopNativeListening\(\)/, 'the cross never stops the listener');

# With the soft keyboard up the bubble leaves his side and takes the same fixed
# strip the WebUI's lifted search row uses: full width between side margins, its
# foot on the keyboard top and no tail. When the keys go it returns to its
# 300dp panel beside his face.
like($overlay, qr/JawnCompanionBubble\.bubbleAnchoredWidth\(usable\[0\], anchorMargin\)/,
	'the keyboarded bubble spans the glass between side margins');
like($overlay, qr/JawnCompanionBubble\.bubbleAnchoredTop\(keyboardTop, cardH, topMargin\)/,
	'and its foot rests on the keyboard top edge');
like($overlay, qr/bubble\.setTail\("none", 0\)/, 'the anchored strip drops the tail');
like($overlay, qr/else if \("below"\.equals\(side\)\) \{ t = Math\.round\(tailLength\); \}/,
	'a bubble with no tail keeps no tail padding');
like($overlay, qr/if \(!"none"\.equals\(side\)\) \{[\s\S]{0,2400}cardPath\.op\(tailPath, Path\.Op\.UNION\);/,
	'and draws no tail while anchored');
like($overlay, qr/int ime = bubbleImeHeight > 0 \? bubbleImeHeight : imeHeightPx\(app\);/,
	'the bubble reads its own IME insets');
like($overlay, qr/int cardW = Math\.min\(dp\(app, 300\)[\s\S]{0,900}bubbleAnchoredWidth/,
	'the regular 300dp panel returns when the keyboard closes');

my ($hide) = $overlay =~ /(private static void hideBubble\(\).*?\n    \})/s;
ok(defined $hide, 'the bubble hide helper is readable');
unlike($hide, qr/voiceConverse = false;/, 'hiding the bubble leaves converse listening intact');
like($hide, qr/if \(listeningUnderstood\) \{ hideListeningRing\(\); \}/, 'dismissing the bubble drops the pending green ring');

my ($label) = $overlay =~ /(private static void updateMicLabel\(\).*?\n    \})/s;
ok(defined $label, 'the mic label helper is readable');
like($label, qr/bubbleClose\.setContentDescription\("Dismiss"\)/,
	'the cross is always labelled as a dismiss, not a stop');

my ($tap) = $overlay =~ /(private static void tapFace\(\).*?\n    \})/s;
ok(defined $tap, 'the face tap handler is readable');
like($tap, qr/if \(now - lastTapAt < 320\)[\s\S]*?hideBubble\(\);[\s\S]*?stopNativeListening\(\);[\s\S]*?startListening\(\)/,
	'the double tap puts the bubble away and toggles listening');

# The phone is a listener in the house's voice arbitration too: double-tap
# listening claims the room and releases it on stop, without a chime into the
# open microphone.
unlike($overlay, qr/JawnChime/, 'the phone plays no listening chime');
ok(!-e "$root/app/src/main/java/com/jawnos/app/JawnChime.java",
	'the old chime class is gone');
like($overlay, qr{/manager/sound/wake/claim}, 'the phone posts the claim route');
like($overlay, qr/&explicit=/, 'the phone claim is an explicit action');
like($overlay, qr/private static void claimPhone/, 'the claim helper exists');
like($overlay, qr/phoneListenStart\(\);/, 'a native listen starts the claim');
like($overlay, qr/phoneListenStop\(\);/, 'a stop releases the room');
like($overlay, qr{voiceConverse = false;\n\s+phoneListenStop\(\);}, 'bye jawn releases the room');

# The always-on wake word: the same microWakeWord model as the watch/deck/
# desktop, a foreground service, and a claim that yields before opening the
# microphone.
like($overlay, qr/&preference=/, 'the phone claim sends its per-device preference');
like($overlay, qr/if \(!granted\)/, 'a passive wake handles the arbiter yield');
like($overlay, qr/public static void startFromWakeWord/, 'the wake service can open the listening turn');
like($overlay, qr/claimPhone\(true, false, phoneWakeConfidence, phoneWakeSnr/, 'a wake claim carries the model probability');
like($overlay, qr/JawnWakeService\.pause\(app\)/, 'the gate pauses while the recognizer listens');
like($overlay, qr/JawnWakeService\.resume\(app\)/, 'and re-arms when the turn ends');

my $service = read_file("$root/app/src/main/java/com/jawnos/app/JawnWakeService.java");
like($service, qr/FOREGROUND_SERVICE_TYPE_MICROPHONE/, 'the wake listener is a microphone foreground service');
like($service, qr/new JawnWakeWord\.Detector/, 'it runs the shared wake-word model');
like($service, qr/startFromWakeWord/, 'a wake hands off to the companion overlay');
like($service, qr/"gate_ready"/, 'it writes the same voice-state.json the Sound page reads');
like($service, qr/public static void pause/, 'the overlay can pause the gate');
like($service, qr/public static void resume/, 'and resume it');

my $word = read_file("$root/app/src/main/java/com/jawnos/app/JawnWakeWord.java");
like($word, qr/System\.loadLibrary\("jawnwake"\)/, 'the feature front-end is the native library');
like($word, qr/org\.tensorflow\.lite\.Interpreter/, 'the model runs on the TFLite Java runtime');
like($word, qr/overCutoff\(\)/, 'the five-window cutoff matches the desktop gate');
like($word, qr/R = 0\.995f/, 'the one-pole high pass matches the gate');

my $jni = read_file("$root/app/src/main/cpp/JawnWakeWordJni.cpp");
like($jni, qr/jawn_features_process/, 'the JNI shim calls the shared feature front-end');
like($jni, qr/Java_com_jawnos_app_JawnWakeWord_nativeProcess/, 'the JNI export matches the Java method');

my $cmake = read_file("$root/app/src/main/cpp/CMakeLists.txt");
like($cmake, qr/add_library\(jawnwake SHARED/, 'the wake-word library is built by CMake');
like($cmake, qr/micro_features/, 'from the micro_features front-end sources');
like($cmake, qr/JawnWakeWordJni\.cpp/, 'and its JNI shim');

my $manifest = read_file("$root/app/src/main/AndroidManifest.xml");
like($manifest, qr/android:name="\.app\.JawnWakeService"/, 'the wake service is declared');
like($manifest, qr/foregroundServiceType="microphone"/, 'with the microphone foreground type');
like($manifest, qr/com\.jawnos\.app\.JAWN_WAKE_WORD/, 'the wake-word control broadcast is registered');
my $receiver = read_file("$root/app/src/main/java/com/jawnos/app/JawnWakeReceiver.java");
like($receiver, qr/WAKE_WORD_ACTION/, 'the receiver dispatches the wake-word action');
like($receiver, qr/JawnWakeService\.start\(/, 'and starts the service');

my $gradle = read_file("$root/app/build.gradle");
like($gradle, qr/org\.tensorflow:tensorflow-lite:/, 'the TFLite runtime is an app dependency');
for my $model (qw(hey_jawn jawn_do vad)) {
	ok(-s "$root/app/src/main/assets/wake/$model.tflite", "the $model model is packaged");
}

done_testing();
