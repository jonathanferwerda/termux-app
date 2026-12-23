#!/usr/bin/perl
# tests-for: app/src/main/cpp/JawnEngineLib.h app/src/main/cpp/JawnAudioEngineJni.cpp app/src/main/cpp/JawnNativeUiJni.cpp app/src/main/java/com/jawnos/app/JawnAudioEngine.java app/src/main/java/com/jawnos/app/JawnNativeUi.java app/src/main/java/com/jawnos/app/JawnRuntime.java
# The native engines can be refreshed by the runtime part path without an APK
# reinstall: a memfd-loaded lib from $PREFIX/lib with the APK copy as fallback,
# and a runtime manifest fetched beside the runtime archives.
use strict;
use warnings;
use Test::More;
use FindBin;

my $root = "$FindBin::Bin/../..";
sub slurp { my ($p) = @_; open my $fh, '<', $p or die "$p: $!\n"; local $/; my $t = <$fh>; close $fh; return $t // ''; }

my $header = slurp("$root/app/src/main/cpp/JawnEngineLib.h");
like($header, qr/SYS_memfd_create/, 'the loader copies a runtime lib to a memfd');
like($header, qr/ANDROID_DLEXT_USE_LIBRARY_FD/, 'and loads it by fd');
like($header, qr/dlopen\(library/, 'falling back to the APK library');

my $audio = slurp("$root/app/src/main/cpp/JawnAudioEngineJni.cpp");
like($audio, qr/jawn_engine_lib::open\(kLibrary/, 'the audio shim uses the runtime-first loader');
like($audio, qr/JawnAudioEngine_nativeSetLibraryDir/, 'and takes the runtime lib dir from Java');
my $ui = slurp("$root/app/src/main/cpp/JawnNativeUiJni.cpp");
like($ui, qr/jawn_engine_lib::open\(kLibrary/, 'the UI shim uses it too');

my $java = slurp("$root/app/src/main/java/com/jawnos/app/JawnAudioEngine.java");
like($java, qr/nativeSetLibraryDir\(JawnConstants\.TERMUX_LIB_PREFIX_DIR_PATH\)/,
	'JawnAudioEngine passes $PREFIX/lib');
like(slurp("$root/app/src/main/java/com/jawnos/app/JawnNativeUi.java"),
	qr/nativeSetLibraryDir\(JawnConstants\.TERMUX_LIB_PREFIX_DIR_PATH\)/,
	'JawnNativeUi passes it too');

my $runtime = slurp("$root/app/src/main/java/com/jawnos/app/JawnRuntime.java");
like($runtime, qr/MANIFEST_CACHE/, 'the runtime caches a remote jawnrt.json');
like($runtime, qr/BASE \+ MANIFEST/, 'and refreshes it from the fixed release tag');
like($runtime, qr/refreshManifestInBackground\(app\)/, 'after the start-time core check');
like($runtime, qr/localArchive\(context, file\)/, 'a part prefers a local staged archive');
like($runtime, qr/refreshManifestInBackground/, 'the manifest refresh starts parts sync');
done_testing();
