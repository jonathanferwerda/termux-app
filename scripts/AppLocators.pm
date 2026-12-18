package AppLocators;

# Shared symbol/chunk machinery for scripts/where.pl and scripts/code_index.pl
# in the termux-app fork. Deliberately standalone (core Perl + DBI only for the
# index): these tools must run from a plain checkout or worktree without
# booting the JawnOS app, mirroring ~/jawnos/scripts/where.pl's "maps are read,
# never loaded" rule.
#
# The three forks under ~/jawnos-app (termux-app, termux-api,
# termux-am-library) form one product surface, so a lookup spans every sibling
# repo that is present. A worktree of termux-app lives at
# ~/jawnos-app/worktrees/<task>, so the container is found by walking up to a
# directory that holds termux-app/ (or the sibling names) as a git checkout.

use strict;
use warnings;

use File::Find ();
use Cwd qw(abs_path);
use Digest::SHA qw(sha256_hex);

require Exporter;
our @ISA = qw(Exporter);
our @EXPORT_OK = qw(
	find_repos source_files is_source_path indexed_path slurp file_symbols
	symbol_body_range brace_delta chunk_file words query_terms chunk_words
	literal_words edit_distance text_hash manifest_components pruned_path
);

my %EXT = map { $_ => 1 } qw(java kt kts cpp cc c h hpp);

sub text_hash { sha256_hex(defined $_[0] ? $_[0] : '') }

# The file types the chunker reads. code_index.pl's due fingerprint asks this
# too, so a change to a file no chunk holds (app/build.gradle, docs, a Gradle
# script) never invalidates the index or defeats --if-due.
sub is_source_path {
	my ($path) = @_;
	my ($ext) = defined $path ? $path =~ /\.([^.]+)\z/ : ();
	return 0 unless defined $ext;
	return $EXT{ lc $ext } ? 1 : 0;
}

# The files the semantic index holds: the locator's source types minus the unit
# and instrumentation tests. A task in the person's words kept landing on a
# test's copy of those words (a sensor test ranked above JawnSensors), while a
# test is still one `where.pl <TestName>` away. code_index.pl applies this to
# the chunks and to the due fingerprint, so a test edit neither embeds nor
# invalidates anything, and the locator keeps indexing tests by name.
sub indexed_path {
	my ($path) = @_;
	return 0 unless is_source_path($path);
	return 0 if $path =~ m{(?:^|/)src/(?:test|androidTest)/};
	return 1;
}

sub slurp {
	my ($path) = @_;
	open(my $fh, '<', $path) or return undef;
	local $/;
	my $text = <$fh>;
	close $fh;
	return defined $text ? $text : '';
}

# Build output and VCS internals are never source. A Gradle build/ tree is the
# usual offender; the locator that reads it answers with generated code.
sub pruned_path {
	my ($path) = @_;
	return $path =~ m{(?:^|/)(?:\.git|\.gradle|build|\.cxx|externalNativeBuild|node_modules|__pycache__)(?:/|\z)} ? 1 : 0;
}

# The repos a lookup covers, rooted at $root (default: the checkout this
# module was loaded from). $root may be a primary checkout, a worktree under
# worktrees/<task>, or the ~/jawnos-app container itself.
sub find_repos {
	my ($root) = @_;
	$root = '.' unless defined $root && length $root;
	$root =~ s{/+$}{};

	my @container_candidates = ($root);
	# <container>/worktrees/<task> -> <container>
	push @container_candidates, $1 if $root =~ m{^(.*)/worktrees/[^/]+$};
	push @container_candidates, "$root/..";

	my %seen;
	my %by_name;
	my @repos;
	my $add = sub {
		my ($name, $dir) = @_;
		return unless defined $dir && -d $dir && (-d "$dir/.git" || -f "$dir/.git");
		# Canonicalise so "~/jawnos-app/termux-app/../termux-api" never leaks
		# into --repos output or defeats the seen-dir dedupe.
		$dir = abs_path($dir) // $dir;
		# The root wins its name: a termux-app worktree must not also pull in
		# the primary checkout of the same fork as a second "termux-app".
		return if $seen{$dir}++ || $by_name{$name}++;
		push @repos, { name => $name, dir => $dir };
	};

	# The root itself first, under whatever name it carries, so a single-repo
	# --root (a fixture tree in a test) answers with bare relative paths.
	if (-f "$root/.git" || -d "$root/.git") {
		my ($base) = $root =~ m{([^/]+)/?\z};
		$base = 'termux-app' if $base eq 'worktrees' || $root =~ m{/worktrees/[^/]+$};
		$add->($base, $root);
	}

	for my $container (@container_candidates) {
		for my $name (qw(termux-app termux-api termux-am-library)) {
			$add->($name, "$container/$name");
		}
		last if @repos > 1;
	}
	# A --root that is a plain tree (tests, a detached index tree): one repo.
	unless (@repos) {
		push @repos, { name => 'root', dir => $root };
	}
	return @repos;
}

sub source_files {
	my ($repo) = @_;
	my $dir = $repo->{'dir'};
	my @out;
	File::Find::find({
		no_chdir => 1,
		wanted   => sub {
			my $path = $File::Find::name;
			if (-d $path) { $File::Find::prune = 1 if pruned_path($path); return; }
			return unless -f $path;
			return unless is_source_path($path);
			push @out, $path;
		},
	}, $dir) if -d $dir;
	return sort @out;
}

# --- symbol parsing ---------------------------------------------------------

my %KEYWORD = map { $_ => 1 } qw(if for while switch catch return new synchronized assert throw throws else do try finally instanceof super this);

# app/src/main/AndroidManifest.xml components: [tag, name, line]
sub manifest_components {
	my ($repo) = @_;
	my $dir = $repo->{'dir'};
	my @manifests;
	File::Find::find({
		no_chdir => 1,
		wanted   => sub {
			my $path = $File::Find::name;
			if (-d $path) { $File::Find::prune = 1 if pruned_path($path); return; }
			push @manifests, $path if $path =~ m{/AndroidManifest\.xml\z};
		},
	}, $dir) if -d $dir;
	my @out;
	for my $path (sort @manifests) {
		my $text = slurp($path) // next;
		my @lines = split /\n/, $text, -1;
		my $tag = '';
		for my $i (0 .. $#lines) {
			$tag = $1 if $lines[$i] =~ /<(activity|activity-alias|service|receiver|provider|application)\b/;
			next unless $lines[$i] =~ /android:name\s*=\s*"([^"]+)"/;
			my $name = $1;
			next unless $name =~ /^\.?[A-Za-z_][\w.]*$/ && $name !~ /^android\./;
			push @out, { tag => $tag, name => $name, path => $path, line => $i + 1 };
		}
	}
	return @out;
}

# Every declaration in one source file: {name, kind, line, end, package}.
# kind is class/method/function/define; end is filled by symbol_body_range's
# caller via brace matching here (0 for a bodyless declaration).
sub file_symbols {
	my ($path, $text) = @_;
	$text = slurp($path) unless defined $text;
	return [] unless defined $text && length $text;
	my @lines = split /\n/, $text, -1;
	my ($ext) = $path =~ /\.([^.]+)\z/;
	$ext = lc($ext // '');
	my @syms;
	my $package = '';
	my $class = '';

	for my $i (0 .. $#lines) {
		my $line = $lines[$i];
		$package = $1 if $line =~ /^\s*package\s+([\w.]+)\s*;/;
		next if $line =~ /^\s*(?:\/\/|\*|\/\*|#)/ && $ext ne 'c' && $ext ne 'h' && $ext ne 'cpp' && $ext ne 'cc' && $ext ne 'hpp';

		if ($ext eq 'java') {
			if ($line =~ /^\s*(?:(?:public|private|protected|static|final|abstract|strictfp|sealed|non-sealed)\s+)*(?:<[^>]+>\s+)?(class|interface|enum|record)\s+([A-Za-z_]\w*)/) {
				my ($kind, $name) = ($1, $2);
				$class = $name;
				push @syms, { name => $name, kind => $kind eq 'record' ? 'class' : $kind, line => $i + 1, package => $package };
				next;
			}
			# Method/constructor: a modifier, a return type, the name, '('.
			# Constructors drop the return type. A field initializer such as
			# `new Handler(...)` has no modifier and never matches.
			if ($line =~ /^\s*((?:(?:public|private|protected|static|final|synchronized|native|abstract|strictfp|default)\s+)+)(?:<[^>]+>\s+)?([\w.\[\]<>, ?]+?)\s+([A-Za-z_]\w*)\s*\(/
				&& !$KEYWORD{ $3 }
				&& $2 !~ /\b(return|new|throw)\b/) {
				push @syms, { name => $3, kind => 'method', line => $i + 1, package => $package, class => $class };
				next;
			}
			if (length $class
				&& $line =~ /^\s*((?:(?:public|private|protected)\s+)+)$class\s*\(/) {
				push @syms, { name => $class, kind => 'method', line => $i + 1, package => $package, class => $class };
				next;
			}
		}
		elsif ($ext eq 'kt' || $ext eq 'kts') {
			if ($line =~ /^\s*(?:(?:public|private|internal|protected|open|final|abstract|sealed|data|override|suspend|inline)\s+)*(class|interface|object|sealed\s+class)\s+([A-Za-z_]\w*)/) {
				my $kind = $1 =~ /class/ ? 'class' : $1;
				$class = $2;
				push @syms, { name => $2, kind => $kind, line => $i + 1, package => $package };
				next;
			}
			if ($line =~ /^\s*(?:(?:public|private|internal|protected|open|override|suspend|inline|operator)\s+)*fun\s+(?:<[^>]+>\s+)?([A-Za-z_]\w*)\s*\(/) {
				push @syms, { name => $1, kind => 'method', line => $i + 1, package => $package, class => $class };
				next;
			}
		}
		elsif ($ext =~ /^(?:cpp|cc|c|h|hpp)$/) {
			if ($line =~ /^\s*#\s*define\s+([A-Za-z_]\w*)/) {
				push @syms, { name => $1, kind => 'define', line => $i + 1, package => '', class => '' };
				next;
			}
			if ($line =~ /^\s*(?:class|struct|union|enum)\s+([A-Za-z_]\w*)/) {
				$class = $1;
				push @syms, { name => $1, kind => 'class', line => $i + 1, package => '', class => '' };
				next;
			}
			if ($line =~ /^\s*(?:namespace)\s+([A-Za-z_][\w:]*)/) {
				push @syms, { name => $1, kind => 'namespace', line => $i + 1, package => '', class => '' };
				next;
			}
			# Split signature: the return type sits on the previous line and
			# the name opens this one — the JNI house style
			# (extern "C" JNIEXPORT <type> JNICALL / Java_..._name(...)).
			if ($line =~ /^\s*([A-Za-z_]\w*)\s*\(/ && !$KEYWORD{$1}) {
				my $fname = $1;
				my $prev = '';
				for (my $k = $i - 1; $k >= $i - 2 && $k >= 0; $k--) {
					next if $lines[$k] =~ /^\s*$/;
					$prev = $lines[$k];
					last;
				}
				my $typed = $prev =~ /^\s*(?:extern\s+"C"\s+)?(?:[\w:<>*&\[\]]+\s*)+\s*$/
					|| $prev =~ /\bJNIEXPORT\b|\bJNICALL\b/;
				if ($typed) {
					my $open = $line =~ /\{/ ? 1 : 0;
					if (!$open) {
						for my $j ($i + 1 .. $i + 4) {
							last if $j > $#lines;
							$open = 1 if $lines[$j] =~ /\{/;
							last if $lines[$j] =~ /\S/;
						}
					}
					push @syms, { name => $fname, kind => 'function', line => $i + 1, package => '', class => $class } if $open;
					next if $open;
				}
			}
			# A definition starts with a return type and opens a brace (the
			# shape scripts/where.pl uses for firmware sketches). Prototypes
			# end in ';' and are not definitions.
			if ($line =~ /^\s*(?!if\b|for\b|while\b|switch\b|return\b|else\b|case\b|do\b)
					(?:[\w:<>*&\[\]]+\s+)+[*&]?\s*([A-Za-z_]\w*)\s*\([^;]*\)\s*(?:const\s*)?(?:\{|\z)/x) {
				my $fname = $1;
				if (!$KEYWORD{$fname}) {
				# Require the brace on this line or the next nonblank one, so a
				# call still being written is not claimed as a definition.
				my $open = $line =~ /\{/ ? 1 : 0;
				if (!$open) {
					for my $j ($i + 1 .. $i + 3) {
						last if $j > $#lines;
						$open = 1 if $lines[$j] =~ /\{/;
						last if $lines[$j] =~ /\S/;
					}
				}
				push @syms, { name => $fname, kind => 'function', line => $i + 1, package => '', class => $class } if $open;
				}
				next;
			}
		}
	}

	# Fill end lines by brace matching; a following symbol that starts before
	# this one's brace closes (an inner class, a lambda-free sibling) still
	# gets its own range from its own line.
	for my $s (@syms) {
		$s->{'end'} = symbol_body_range(\@lines, $s->{'line'});
	}
	return \@syms;
}

sub brace_delta {
	my ($line) = @_;
	return 0 if $line =~ /^\s*(\/\/|#)/;
	$line =~ s{/\*.*?\*/}{}g;
	my $delta = 0;
	my $quote;
	for (my $i = 0; $i < length $line; $i++) {
		my $c = substr($line, $i, 1);
		if (defined $quote) {
			if ($c eq '\\') { $i++; next; }
			$quote = undef if $c eq $quote;
			next;
		}
		last if $c eq '/' && substr($line, $i + 1, 1) eq '/';
		if ($c eq q{"} || $c eq q{'} || $c eq q{`}) { $quote = $c; next; }
		$delta++ if $c eq '{';
		$delta-- if $c eq '}';
	}
	return $delta;
}

# 1-based last line of the body that starts at $start_line, or $start_line for
# a bodyless declaration (a ';' prototype, a one-line Kotlin function).
sub symbol_body_range {
	my ($lines, $start_line) = @_;
	my $i = $start_line - 1;
	return $start_line if $i < 0 || $i > $#$lines;
	my $first = $lines->[$i] // '';
	return $start_line if $first =~ /;\s*(?:\/\/.*)?$/ && $first !~ /\{/ && $first !~ /=>/;
	my $depth = 0;
	my $opened = 0;
	for my $j ($i .. $#$lines) {
		my $d = brace_delta($lines->[$j]);
		$depth += $d;
		$opened = 1 if $d > 0;
		return $j + 1 if $opened && $depth <= 0;
		return $start_line if !$opened && $j >= $i + 12;
	}
	return $opened ? scalar @$lines : $start_line;
}

# --- words (the lexical half of the index, mirroring CodeIndex.pm) ----------

my %STOP = map { $_ => 1 } qw(
	a an and are as at be but by do does for from has have if in into is it its
	of on or that the their then there these this to was were will with you your
	we our i me my he she they them his her not no can cannot
);

sub words {
	my ($text) = @_;
	return () unless defined $text && length $text;
	my @out;
	foreach my $raw (split /[^A-Za-z0-9_]+/, $text) {
		next unless length $raw;
		foreach my $snake (split /_+/, $raw) {
			next unless length $snake;
			my @humps = split /(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])/, $snake;
			foreach my $part (@humps) {
				next unless length $part;
				my $word = lc $part;
				next if length($word) < 2;
				push @out, $word;
			}
		}
	}
	return @out;
}

sub query_terms {
	my ($text) = @_;
	my %seen;
	my @terms;
	for my $word (words($text)) {
		next if $STOP{$word};
		next if $seen{$word}++;
		push @terms, $word;
	}
	@terms = grep { length $_ >= 2 } @terms;
	return @terms;
}

my %LITERAL_NOISE = map { $_ => 1 } qw(
	div span button class role type data aria checked true false null undefined function none click
);

sub literal_words {
	my ($body) = @_;
	return () unless defined $body && length $body;
	my @lits;
	while ($body =~ /"([^"\n]{2,})"/g) { push @lits, $1; }
	while ($body =~ /'([^'\n]{2,})'/g) { push @lits, $1; }
	my @out;
	foreach my $lit (@lits) {
		my $s = $lit;
		$s =~ s/^\s+|\s+$//g;
		next unless length $s;
		next if $LITERAL_NOISE{ lc $s };
		my $phrase = $s =~ /\s/ ? 1 : 0;
		my $capitalized = $s =~ /^[A-Z]/ ? 1 : 0;
		next unless $phrase || $capitalized;
		foreach my $word (words($s)) {
			next if $LITERAL_NOISE{$word};
			push @out, $word;
		}
	}
	return @out;
}

sub chunk_words {
	my ($path, $name, $regional, $body) = @_;
	my %seen;
	my @out;
	my $push = sub {
		return if @out >= 80;
		foreach my $word (@_) {
			next if $seen{$word}++;
			push @out, $word;
			last if @out >= 80;
		}
	};
	$push->(literal_words($body));
	$push->(query_terms($name)) if defined $name && length $name;
	$push->(words($path)) if defined $path && length $path;
	$push->(words(join(' ', @$regional))) if ref $regional eq 'ARRAY' && @$regional;
	return join(' ', @out);
}

# --- chunking (mirrors code_index_chunk_file, for Java/Kotlin/C++) ----------
#
# One chunk per method/function, plus one class chunk per top-level type so a
# plain-words query ("tailnet supervisor retry ladder") lands on the type even
# when no single method carries every word. Long bodies spill into window
# chunks (name~2, ...) exactly as in ~/jawnos; the primary chunk keeps the
# exact symbol name.
our $MAX_CHARS = 1600;
our $WINDOW_CHARS = 1100;
our $WINDOWS_MAX = 7;

sub chunk_file {
	my ($path, $text) = @_;
	return [] unless defined $path && defined $text && length $text;
	my @lines = split /\n/, $text, -1;
	my $syms = file_symbols($path, $text);
	my @out;
	my %seen;

	my $doc_before = sub {
		my ($i) = @_;    # 0-based declaration index
		my @doc;
		my $d = $i - 1;
		while ($d >= 0 && $lines[$d] =~ /^\s*(?:#|\/\/|\*|\/\*)/) {
			unshift @doc, $lines[$d];
			$d--;
		}
		return \@doc;
	};
	my $regional_before = sub {
		my ($i) = @_;
		my @regional;
		my $floor = $i - 80;
		$floor = 0 if $floor < 0;
		for (my $r = $i - 1; $r >= $floor; $r--) {
			my $cl = $lines[$r];
			if ($cl =~ /^\s*(?:#|\/\/|\*|\/\*)/) {
				$cl =~ s{^\s*(?:\/\/+|#+|\/\*+|\*+)\s*}{};
				push @regional, $cl if length $cl;
			}
		}
		return \@regional;
	};

	for my $s (@$syms) {
		my $i = $s->{'line'} - 1;
		my $end = $s->{'end'} - 1;
		$end = $i if $end < $i;
		my @doc = @{ $doc_before->($i) };
		my $body = join "\n", @lines[$i .. $end];
		my $comment_src = (@doc || length($body) < 400) ? \@doc : $regional_before->($i);
		my $words = chunk_words($path, $s->{'name'}, $comment_src, $body);
		my @parts = ((length $words ? "words: $words" : ()), @doc, $body);
		# The header names the file, the kind and the symbol - never the line
		# numbers. Those live in the row's columns and are served from there; in
		# the embedded text they moved every chunk's hash whenever a line above
		# it moved, so one inserted line re-embedded every symbol below it (a
		# 104-line release re-embedded 274 chunks where 38 had really changed).
		# legacy_hash keeps an index built under the old header usable: its
		# vectors are reused, not re-embedded, on the first build after the
		# change (code_index.pl accepts it as the same text).
		my $head = "$path $s->{'kind'} $s->{'name'}";
		my $legacy_head = "$path:" . ($i + 1) . '-' . ($end + 1) . " $s->{'kind'} $s->{'name'}";
		my $full = join "\n", $head, @parts;
		my $base = "$path#$s->{'name'}";
		my $id = $seen{$base}++ ? $base . ':' . ($i + 1) : $base;
		push @out, {
			id => $id, path => $path, name => $s->{'name'}, kind => $s->{'kind'},
			start => $i + 1, end => $end + 1, words => $words,
			text => substr($full, 0, $MAX_CHARS),
			legacy_hash => text_hash(substr(join("\n", $legacy_head, @parts), 0, $MAX_CHARS)),
		};
		if (length $full > $MAX_CHARS) {
			my @blines = @lines[$i .. $end];
			my @segs;
			my ($seg_start, $seg_text) = (0, '');
			foreach my $li (0 .. $#blines) {
				if (length $seg_text
					&& length($seg_text) + length($blines[$li]) + 1 > $WINDOW_CHARS) {
					push @segs, [$seg_start, $li - 1, $seg_text];
					$seg_start = $li;
					$seg_text = '';
				}
				$seg_text .= ($seg_text eq '' ? '' : "\n") . $blines[$li];
			}
			push @segs, [$seg_start, $#blines, $seg_text] if length $seg_text;
			foreach my $si (1 .. $#segs) {
				last if $si > $WINDOWS_MAX;
				my ($s0, $s1, $stext) = @{ $segs[$si] };
				my @wparts = ((length $words ? "words: $words" : ()), @doc, $stext);
				my $wtxt = join "\n", $head, @wparts;
				my $wlegacy = "$path:" . ($i + $s0 + 1) . '-' . ($i + $s1 + 1) . " $s->{'kind'} $s->{'name'}";
				push @out, {
					id => $id . '~' . ($si + 1), path => $path,
					name => $s->{'name'} . '~' . ($si + 1), kind => $s->{'kind'},
					start => $i + $s0 + 1, end => $i + $s1 + 1, words => $words,
					text => substr($wtxt, 0, $MAX_CHARS),
					legacy_hash => text_hash(substr(join("\n", $wlegacy, @wparts), 0, $MAX_CHARS)),
				};
			}
		}
	}
	return \@out;
}

# --- near misses --------------------------------------------------------------

sub edit_distance {
	my ($a, $b, $max) = @_;
	return 0 if $a eq $b;
	return if abs(length($a) - length($b)) > $max;
	my @previous = (0 .. length $b);
	for my $i (1 .. length $a) {
		my @row = ($i);
		my $least = $i;
		my $ca = substr($a, $i - 1, 1);
		for my $j (1 .. length $b) {
			my $value = $previous[$j - 1] + ($ca eq substr($b, $j - 1, 1) ? 0 : 1);
			my $deletion = $previous[$j] + 1;
			my $insertion = $row[$j - 1] + 1;
			$value = $deletion if $deletion < $value;
			$value = $insertion if $insertion < $value;
			$row[$j] = $value;
			$least = $value if $value < $least;
		}
		return if $least > $max;
		@previous = @row;
	}
	return $previous[length $b] <= $max ? $previous[length $b] : undef;
}

1;
