#!/usr/bin/perl

# Where does a name live in the JawnOS Android forks? One line, instead of
# grepping three Gradle trees.
#
#   perl scripts/where.pl JawnTailnetService
#   perl scripts/where.pl com.jawnos.app.JawnTailnetService
#   perl scripts/where.pl nextDelay            # a method, in any fork
#   perl scripts/where.pl JawnBleService       # also: its manifest component
#   perl scripts/where.pl app/src/main/java/com/jawnos/app/JawnTailnetService.java
#   perl scripts/where.pl JawnTailnetService.java
#   perl scripts/where.pl --outline app/src/main/java/com/jawnos/app/JawnTailnetService.java
#   perl scripts/where.pl --repos              # the sibling forks this covers
#   perl scripts/where.pl --terse nextDelay
#   perl scripts/where.pl --context 6 nextDelay
#
# The Android counterpart of ~/jawnos/scripts/where.pl: it reads the tree,
# never boots Gradle. Declarations are Java/Kotlin/C++ types and methods
# (AppLocators.pm), components come from every AndroidManifest.xml, and a
# name no declaration owns falls through to mentions in the forks' JAWNOS.md
# delta chronicles, then to `near` lines (edit distance for a typo, shared
# camelCase word for a guess). With no near line it asks the semantic index
# itself (scripts/code_index.pl --query) and prints its top matches, so one
# lookup answers "what is this thing called"; --no-semantic keeps the old
# command hint instead.
#
# Output is `kind<TAB>name<TAB>repo/path:line` (or just `repo/path:line`
# with --terse), so several names can be asked at once and parsed by eye.
# Exits 0 if anything was found, 1 on a pure miss.
#
# Every lookup is recorded in the house where_calls table (the same ledger
# ~/jawnos/scripts/where.pl writes), so Configure -> System shows the Android
# locator's hit rate beside the cost ledger. --no-log skips the row.

use strict;
use warnings;

use Cwd qw(abs_path getcwd);
use FindBin ();
use Getopt::Long qw(GetOptions);
use JSON::PP ();
use POSIX qw(strftime);
use Sys::Hostname qw(hostname);

use lib $FindBin::Bin;
use AppLocators qw(find_repos source_files slurp file_symbols manifest_components edit_distance words);

my @raw_argv = @ARGV;
my $real_root = abs_path("$FindBin::Bin/..");
my $root   = $real_root;
my $context = 0;
my $limit   = 12;
my $terse   = 0;
my $body_flag;
my $body_lines = 16;
my $outline = 0;
my $list_repos = 0;
my $no_log = 0;
my $no_semantic = 0;
my $help    = 0;
my @near_offered;
my $where_semantic = 0;

GetOptions(
	'context=i'    => \$context,
	'limit=i'      => \$limit,
	'terse'        => \$terse,
	'body!'        => \$body_flag,
	'body-lines=i' => \$body_lines,
	'outline'      => \$outline,
	'repos'        => \$list_repos,
	'root=s'       => \$root,
	'no-log'       => \$no_log,
	'no-semantic'  => \$no_semantic,
	'help|h'       => \$help,
) or usage(2);

usage(0) if $help;
usage(2) unless defined $root && length $root && -d $root;

# A fixture tree never writes to the real ledger; an explicit JAWNOS_WHERE_DB
# opts in (the locator test uses that).
my $log_enabled = !$no_log && !$ENV{'JAWNOS_WHERE_LOG_OFF'}
	&& ($root eq $real_root || defined $ENV{'JAWNOS_WHERE_DB'});

my @repos = find_repos($root);

if ($list_repos) {
	for my $r (@repos) {
		my $head = '';
		my $qdir = $r->{'dir'};
		$qdir =~ s/'/'\\''/g;
		if (open(my $fh, '-|', "git -C '$qdir' rev-parse --short HEAD 2>/dev/null")) {
			local $/;
			$head = <$fh> // '';
			$head =~ s/\s+$//;
			close $fh;
		}
		print "repo\t$r->{'name'}\t$r->{'dir'}\t$head\n";
	}
	exit 0;
}

usage(2) unless @ARGV;

# --- load the tree once -------------------------------------------------------
# Every source file is kept in memory: the forks total a few hundred files,
# and a name altitude (declaration, manifest, file, mention) must read the
# same tree or the answers disagree.

my @files;         # {repo, dir, path(abs), rel(repo/path)}
my %by_basename;   # lc basename -> [file...]
my %symbols;       # exact symbol name -> [ {kind,name,file,line,end,package} ]
my %qualified;     # package.Name and package.Class.method -> same
my @manifests;     # AppLocators::manifest_components rows, file annotated
my %declared;      # symbol name -> "repo/path:line" (for near misses)

for my $repo (@repos) {
	for my $path (source_files($repo)) {
		my $rel = $path;
		$rel =~ s{^\Q$repo->{'dir'}\E/+}{};
		my $disp = "$repo->{'name'}/$rel";
		my $file = { repo => $repo->{'name'}, path => $path, rel => $rel, disp => $disp };
		push @files, $file;
		my ($base) = $path =~ m{([^/]+)\z};
		push @{ $by_basename{ lc $base } }, $file;

		my $text = slurp($path) // next;
		$file->{'text'} = $text;
		for my $s (@{ file_symbols($path, $text) }) {
			my $hit = { %$s, file => $file };
			push @{ $symbols{ $s->{'name'} } }, $hit;
			# A JNI entry's short name (Java_..._nativeStart -> nativeStart) is
			# what a reader of the Java side actually says; index it as an
			# alias pointing at the same declaration.
			if ($s->{'name'} =~ /^Java_/ && $s->{'name'} =~ /_(\w+)\z/) {
				push @{ $symbols{$1} }, $hit if $1 ne $s->{'name'};
			}
			$declared{ $s->{'name'} } //= "$disp:$s->{'line'}";
			if (length($s->{'package'} // '')) {
				push @{ $qualified{ "$s->{'package'}.$s->{'name'}" } }, $hit;
				if (length($s->{'class'} // '')) {
					push @{ $qualified{ "$s->{'package'}.$s->{'class'}.$s->{'name'}" } }, $hit;
				}
			}
			elsif (length($s->{'class'} // '') && defined $s->{'package'}) {
				# A method in a file with no package line still qualifies by class.
			}
		}
	}
	for my $c (manifest_components($repo)) {
		my $rel = $c->{'path'};
		$rel =~ s{^\Q$repo->{'dir'}\E/+}{};
		push @manifests, { %$c, disp => "$repo->{'name'}/$rel" };
	}
}

# The delta chronicles: JAWNOS.md in termux-app and termux-api.
my @delta_files;
for my $repo (@repos) {
	my $path = "$repo->{'dir'}/JAWNOS.md";
	next unless -f $path;
	push @delta_files, { repo => $repo->{'name'}, path => $path, disp => "$repo->{'name'}/JAWNOS.md", text => slurp($path) // '' };
}

sub rel_of { $_[0]->{'disp'} }

sub print_extra {
	my ($file, $line) = @_;
	return if $terse;
	my $n = $context ? $context : ($body_flag ? $body_lines : 0);
	return unless $n && $n > 0;
	my @lines = split /\n/, $file->{'text'} // '', -1;
	my $from = $line - 1;
	my $to = $from + $n;
	$to = $#lines if $to > $#lines;
	for my $i ($from .. $to) {
		my $shown = $lines[$i];
		$shown =~ s/\s+\z//;
		print "  $shown\n" if length $shown;
	}
}

sub emit {
	my ($hit, $label) = @_;
	my $file = $hit->{'file'};
	if ($terse) {
		print rel_of($file), ':', $hit->{'line'}, "\n";
	}
	else {
		print "$hit->{'kind'}\t", (defined $label ? $label : $hit->{'name'}), "\t", rel_of($file), ':', $hit->{'line'}, "\n";
	}
	print_extra($file, $hit->{'line'});
	return 1;
}

# --- outline ------------------------------------------------------------------

if ($outline) {
	my $ok = 0;
	for my $raw (@ARGV) {
		my $abs = $raw =~ m{^/} ? $raw : "$root/$raw";
		# A repo-relative path (termux-api/...) resolves against the container.
		if (!-f $abs) {
			for my $repo (@repos) {
				my ($name) = $raw =~ m{^([^/]+)/};
				if (defined $name && $name eq $repo->{'name'}) {
					my $cand = "$repo->{'dir'}" . substr($raw, length $name);
					$abs = $cand if -f $cand;
					last;
				}
			}
		}
		unless (-f $abs) {
			warn "where: no file $raw (--outline reads a file)\n";
			next;
		}
		my $disp = $abs;
		for my $repo (@repos) {
			if ($abs =~ m{^\Q$repo->{'dir'}\E/(.*)}) { $disp = "$repo->{'name'}/$1"; last; }
		}
		my $syms = file_symbols($abs);
		print "$disp\n" if @ARGV > 1;
		for my $s (@$syms) {
			print "$s->{'kind'}\t$s->{'line'}-$s->{'end'}\t$s->{'name'}\n";
		}
		$ok = 1 if @$syms;
	}
	exit($ok ? 0 : 1);
}

# --- lookup -------------------------------------------------------------------

sub normalize {
	my ($raw) = @_;
	my $name = $raw;
	$name =~ s/^\s+|\s+$//g;
	$name =~ s/\s.*$//s;
	return $name;
}

sub lookup {
	my ($raw) = @_;
	my $name = normalize($raw);
	unless (length $name) { warn "where: '$raw' is not a name\n"; return 0; }

	# A path that is a real file: answer with the file (and its outline count).
	if ($name =~ m{/} && $name !~ m{^\w[\w.]*\.[A-Z]} ) {
		for my $repo (@repos) {
			my $cand = $name =~ m{^/} ? $name : "$repo->{'dir'}/$name";
			$cand = "$repo->{'dir'}/" . substr($name, length($repo->{'name'}) + 1)
				if $name =~ m{^\Q$repo->{'name'}\E/};
			next unless -f $cand;
			my $rel = $cand;
			$rel =~ s{^\Q$repo->{'dir'}\E/+}{};
			print $terse ? "$repo->{'name'}/$rel:1\n" : "file\t$name\t$repo->{'name'}/$rel:1\n";
			return 1;
		}
	}

	# A bare filename.
	if ($name =~ /\.([A-Za-z0-9]+)\z/ && $name !~ m{/}) {
		my @hits = grep { -f $_->{'path'} } @{ $by_basename{ lc $name } || [] };
		if (@hits) {
			my $n = 0;
			for my $f (sort { $a->{'disp'} cmp $b->{'disp'} } @hits) {
				print $terse ? "$f->{'disp'}:1\n" : "file\t$name\t$f->{'disp'}:1\n";
				$n++;
				last if $n >= $limit;
			}
			return $n;
		}
	}

	# Fully qualified: com.jawnos.app.JawnTailnetService[.method]
	if ($name =~ /\./ && $qualified{$name}) {
		my $n = 0;
		for my $hit (@{ $qualified{$name} }) { $n += emit($hit, $name); last if $n >= $limit; }
		return $n if $n;
	}

	# An exact symbol: a type first (the name an agent usually means), then
	# methods/functions in file order.
	my @exact = @{ $symbols{$name} || [] };
	if (@exact) {
		my @types = grep { $_->{'kind'} =~ /^(?:class|interface|enum|object|namespace)$/ } @exact;
		my @rest  = grep { $_->{'kind'} !~ /^(?:class|interface|enum|object|namespace)$/ } @exact;
		my $n = 0;
		for my $hit (@types, @rest) {
			$n += emit($hit);
			last if $n >= $limit;
		}
		return $n;
	}

	# A manifest component by simple or suffix name.
	{
		my $base = $name;
		$base =~ s/^.*\.//;
		my @hits = grep { $_->{'name'} eq $name || $_->{'name'} eq ".$base" || $_->{'name'} =~ /\.\Q$base\E\z/ || $_->{'name'} eq $base }
			@manifests;
		if (@hits) {
			my $n = 0;
			for my $c (@hits) {
				print $terse ? "$c->{'disp'}:$c->{'line'}\n"
					: "manifest\t$c->{'name'}\t$c->{'disp'}:$c->{'line'}\n";
				$n++;
				last if $n >= $limit;
			}
			return $n;
		}
	}

	# Mentions in the delta chronicles, then anywhere in source (capped).
	my $hits = 0;
	for my $f (@delta_files) {
		my @lines = split /\n/, $f->{'text'}, -1;
		for my $i (0 .. $#lines) {
			next unless $lines[$i] =~ /(?<![\w.])\Q$name\E(?!\w)/;
			my $shown = $lines[$i];
			$shown =~ s/^\s+//;
			$shown = substr($shown, 0, 160) . '...' if length($shown) > 160;
			print $terse ? "$f->{'disp'}:" . ($i + 1) . "\n"
				: "  $f->{'disp'}:" . ($i + 1) . ": $shown\n";
			last if ++$hits >= $limit;
		}
		last if $hits >= $limit;
	}
	unless ($hits) {
		for my $f (@files) {
			my @lines = split /\n/, $f->{'text'} // '', -1;
			for my $i (0 .. $#lines) {
				next unless $lines[$i] =~ /(?<![\w:])\Q$name\E(?!\w)/;
				my $shown = $lines[$i];
				$shown =~ s/^\s+//;
				$shown = substr($shown, 0, 160) . '...' if length($shown) > 160;
				print $terse ? "$f->{'disp'}:" . ($i + 1) . "\n"
					: "  $f->{'disp'}:" . ($i + 1) . ": $shown\n";
				last if ++$hits >= $limit;
			}
			last if $hits >= $limit;
		}
	}
	return $hits if $hits;

	warn "where: no $name in the forks (declarations, manifests, JAWNOS.md, mentions)\n";
	my $conclusive = print_near($name);
	# A pure miss is the case the index exists for: ask it here, so the agent has
	# the symbols in the same step instead of a command to run next. A near line
	# close enough to be a typo is already the answer, and --terse/--outline asked
	# for a shape, not a search.
	if (!$terse && !$outline && !$no_semantic && !$conclusive
		&& print_semantic($name)) {
		$where_semantic = 1;
		return 1;
	}
	print "  semantic\tperl scripts/code_index.pl --query \"$name\"\n"
		unless $terse || $no_semantic;
	return 0;
}

# Ask the code index the same words. It ranks symbols by meaning, which is what
# a name the locator cannot answer needs; the matches print as
# `path:start-end kind name score`, so the next read has its range. Capped at
# 20s: a hung embedder must not hang the lookup (a down one refuses at once).
sub print_semantic {
	my ($text) = @_;
	my @args = ($^X, "$FindBin::Bin/code_index.pl", '--query', $text, '--limit', 5, '--json');
	push @args, ('--root', $root) if defined $root && length $root;
	my $out = '';
	my $ok = eval {
		local $SIG{'ALRM'} = sub { die "semantic query timed out\n" };
		alarm 20;
		if (open(my $fh, '-|', @args)) {
			local $/;
			$out = <$fh> // '';
			close $fh;
		}
		alarm 0;
		1;
	};
	alarm 0;
	return 0 unless $ok && length $out;
	my $res = eval { JSON::PP->new->decode($out) };
	return 0 unless ref $res eq 'HASH' && $res->{'ok'}
		&& ref $res->{'matches'} eq 'ARRAY' && @{ $res->{'matches'} };
	print "  semantic\tranked by meaning"
		. (length($res->{'model'} // '') ? " (index " . $res->{'model'} . ")" : "") . "\n";
	for my $m (@{ $res->{'matches'} }) {
		printf "  %s:%s-%s\t%s\t%s\t%.3f\n",
			$m->{'path'} // '', $m->{'start'} // '', $m->{'end'} // '',
			$m->{'kind'} // '', $m->{'name'} // '', $m->{'score'} // 0;
	}
	return 1;
}

sub print_near {
	my ($name) = @_;
	my %seen = %declared;
	for my $c (@manifests) {
		my ($base) = $c->{'name'} =~ m{([^.]+)\z};
		$seen{$base} //= "$c->{'disp'}:$c->{'line'}";
	}
	my @picked;
	my %taken;
	my $conclusive = 0;
	for my $cand (typo_near($name, \%seen)) {
		push @picked, $cand;
		$taken{ $cand->[0] } = 1;
		$conclusive = 1 if $cand->[2] == 1;
		last if $conclusive || @picked >= 2;
	}
	unless ($conclusive) {
		for my $cand (word_near($name, \%seen)) {
			next if $taken{ $cand->[0] };
			push @picked, $cand;
			last if @picked >= 3;
		}
	}
	print "  near\t$_->[0]\t$_->[1]\n" for @picked;
	push @near_offered, map { $_->[0] } @picked;
	return $conclusive;
}

sub typo_near {
	my ($name, $seen) = @_;
	my $max = length($name) < 6 ? 1 : 2;
	my @near;
	for my $cand (keys %$seen) {
		next if $cand eq $name;
		next if abs(length($cand) - length($name)) > $max;
		my $d = edit_distance($name, $cand, $max);
		next unless defined $d;
		push @near, [$d, length($cand), $cand];
	}
	@near = sort { $a->[0] <=> $b->[0] || $a->[1] <=> $b->[1] || $a->[2] cmp $b->[2] } @near;
	return map { [$_->[2], $seen->{ $_->[2] }, $_->[0]] } @near;
}

sub word_near {
	my ($name, $seen) = @_;
	my @want = grep { length $_ >= 3 } words($name);
	return () unless @want;
	my %rank;
	for my $cand (keys %$seen) {
		my %part = map { $_ => 1 } words($cand);
		my @shared = grep { $part{$_} } @want;
		next unless @shared;
		my $weight = 0;
		$weight += length for @shared;
		next if @shared == 1 && $weight < 4;
		$rank{$cand} = [scalar @shared, $weight, length $cand];
	}
	return map { [$_, $seen->{$_}] }
		sort { $rank{$b}[0] <=> $rank{$a}[0] || $rank{$b}[1] <=> $rank{$a}[1]
			|| $rank{$a}[2] <=> $rank{$b}[2] || $a cmp $b } keys %rank;
}

my $found = 0;
for my $raw (@ARGV) {
	@near_offered = ();
	$where_semantic = 0;
	my ($text, $hits) = capture_stdout(sub { lookup($raw) });
	print $text;
	where_log(normalize($raw), $hits, $where_semantic ? 'semantic' : 'name', length $text);
	$found += $hits;
}
exit($found ? 0 : 1);

# Run a block with the default output captured, so the ledger can record what
# it printed. Warnings still go to STDERR.
sub capture_stdout {
	my ($code) = @_;
	my $text = '';
	open my $capture, '>', \$text or die "where: cannot capture output: $!\n";
	my $selected = select($capture);
	my @result = eval { $code->() };
	my $error  = $@;
	select($selected);
	close $capture;
	die $error if $error;
	return ($text, @result);
}

# One row per name the locator was asked about, matching the jawnos ledger's
# shape. Guarded end to end: a missing DB or pre-migration install must never
# take a lookup down.
sub where_log {
	my ($name, $hits, $mode, $out_bytes) = @_;
	return 0 unless $log_enabled && defined $name && length $name;
	my $home = $ENV{'HOME'} // '';
	my $db = $ENV{'JAWNOS_WHERE_DB'} || "$home/jawnos/database/jawnos.db";
	return 0 unless -f $db;
	my $ok = eval {
		require DBI;
		my $dbh = DBI->connect("dbi:SQLite:dbname=$db", '', '', {
			RaiseError => 0, PrintError => 0, AutoCommit => 1,
			sqlite_busy_timeout => 2000,
		}) or die "connect\n";
		my $now    = time() * 1000;
		my $minute = strftime('%Y-%m-%d %H:%M', localtime);
		my $uuid   = sprintf('%d-%d-%d', time, $$, int(rand(1_000_000)));
		my $safe   = text_utf8($name);
		$safe =~ s/[\x00-\x1f]+/ /g;
		$safe = substr($safe, 0, 200);
		$dbh->do(
			'insert into where_calls (uuid, machine, minute, name, hit, hits, context, ost, server_time) values (?,?,?,?,?,?,?,?,?)',
			undef, $uuid, hostname(), $minute, $safe, ($hits ? 1 : 0), ($hits || 0),
			where_context($mode, $out_bytes, \@near_offered), $now, $now,
		);
		$dbh->disconnect;
		1;
	};
	return $ok ? 1 : 0;
}

sub text_utf8 {
	my ($text) = @_;
	return '' unless defined $text;
	return $text if utf8::is_utf8($text);
	require Encode;
	my $copy = $text;
	return $text if eval { Encode::decode('UTF-8', $copy, Encode::FB_CROAK()); 1 };
	my $decoded = Encode::decode('UTF-8', $text, Encode::FB_DEFAULT());
	return Encode::encode('UTF-8', $decoded);
}

sub where_context {
	my ($mode, $out_bytes, $near) = @_;
	my $cwd = eval { getcwd() } // ($ENV{'PWD'} // '');
	my $parent = getppid();
	my $parent_cmd = '';
	if ($parent && open(my $fh, '<', "/proc/$parent/cmdline")) {
		local $/;
		$parent_cmd = <$fh> // '';
		close $fh;
		$parent_cmd =~ s/\0/ /g;
		$parent_cmd =~ s/\s+/ /g;
		$parent_cmd =~ s/^\s+|\s+$//g;
	}
	my $grandparent_cmd = '';
	if ($parent && open(my $sf, '<', "/proc/$parent/stat")) {
		local $/;
		my $stat = <$sf> // '';
		close $sf;
		if ($stat =~ /^\d+\s+\(.*\)\s+\S+\s+(\d+)/) {
			my $gp = $1;
			if ($gp && open(my $gf, '<', "/proc/$gp/cmdline")) {
				local $/;
				$grandparent_cmd = <$gf> // '';
				close $gf;
				$grandparent_cmd =~ s/\0/ /g;
				$grandparent_cmd =~ s/\s+/ /g;
				$grandparent_cmd =~ s/^\s+|\s+$//g;
			}
		}
	}
	my $context = {
		cwd         => substr(text_utf8($cwd), 0, 300),
		args        => substr(text_utf8(join(' ', @raw_argv)), 0, 300),
		parent      => substr(text_utf8($parent_cmd), 0, 300),
		grandparent => substr(text_utf8($grandparent_cmd), 0, 300),
		term        => substr(text_utf8($ENV{'TERM_PROGRAM'} // $ENV{'TERM'} // ''), 0, 80),
		agent       => substr(text_utf8($ENV{'JAWNOS_AGENT'} // ''), 0, 80),
		mode        => $mode // 'name',
		out_bytes   => defined $out_bytes ? int($out_bytes) : 0,
	};
	$context->{'near'} = [ map { substr($_, 0, 60) } @$near ] if $near && @$near;
	return JSON::PP->new->canonical->encode($context);
}

sub usage {
	my ($code) = @_;
	print <<'USAGE';
usage: perl scripts/where.pl [options] NAME...

  NAME   a Java/Kotlin/C++ type (JawnTailnetService), a fully-qualified name
         (com.jawnos.app.JawnTailnetService), a method (nextDelay), a
         manifest component, a file path, or a bare filename. Several names
         may be given. All sibling forks under ~/jawnos-app are searched.

Prints kind<TAB>name<TAB>repo/path:line for each hit (--terse: just the
location). A name no declaration owns falls through to the forks' JAWNOS.md
delta chronicles, then to mentions, then to `near` lines; with no near line it
runs the semantic query (scripts/code_index.pl --query) and prints its top
matches. Exits 0 if anything was found.

  --outline FILE   list a file's declarations (kind, line range, name)
  --repos          list the forks covered, with their HEADs
  --context N      print N lines after each hit
  --body           print the declaration's following lines (--body-lines N)
  --terse          print only repo/path:line
  --limit N        cap hits per name (default 12)
  --root DIR       tree to search instead of this checkout's forks
  --no-log         do not record this lookup in ~/jawnos/database/jawnos.db
  --no-semantic    do not ask the semantic index when a name is not found
USAGE
	exit $code;
}
