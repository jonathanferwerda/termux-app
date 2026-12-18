#!/usr/bin/perl

# Build, inspect or query the semantic code index for the JawnOS Android forks.
#
#   perl scripts/code_index.pl --build [--model M] [--db PATH] [--if-due] [--batch N]
#   perl scripts/code_index.pl --report [--db PATH]
#   perl scripts/code_index.pl --query "which service supervises the tailnet retry ladder" [--limit N] [--json]
#   perl scripts/code_index.pl --build --fake-embed     # offline/test vectors
#
# The Android counterpart of ~/jawnos/scripts/code_index.pl (same design, in
# lib/JawnOS/Domain/CodeIndex.pm there): one chunk per Java/Kotlin/C++ method
# plus one per type, a deterministic words line, an FTS5 mirror, and a hybrid
# score (0.6 cosine + 0.2 lexical + 0.2 BM25, cosine+lexical when there is no
# FTS match). Stored machine-locally in SQLite at run/code_index.db beside the
# termux-app checkout (gitignored; never committed), covering all three forks
# under ~/jawnos-app with repo-prefixed paths (termux-api/app/...).
#
# Vectors come from the local Ollama embedding endpoint
# ($JAWNOS_OLLAMA_URL or http://127.0.0.1:11434/api/embed) with the same model
# the house index uses, granite-embedding:278m (512-token context, hence the
# 1,600-char chunk cap in AppLocators). A rebuild re-embeds only chunks whose
# text changed; a model change discards every stored vector rather than
# silently mixing widths. --if-due rebuilds only when the indexed source
# changed: the fingerprint is each tracked source file's blob at HEAD plus
# every dirty or untracked source file's content, so a version bump in
# app/build.gradle (or a docs edit) is a no-op, and the check runs before the
# walk it would skip. --fake-embed swaps the model for a deterministic
# bag-of-words vector so tests and offline checks need no server (the report
# says fake=1; a fake index must never be queried as if it were semantic).

use strict;
use warnings;

use Cwd qw(abs_path);
use Digest::SHA qw(sha256_hex);
use FindBin ();
use Getopt::Long qw(GetOptions);
use HTTP::Tiny ();
use JSON::PP ();

use lib $FindBin::Bin;
use AppLocators qw(find_repos source_files is_source_path indexed_path pruned_path slurp chunk_file words query_terms text_hash);

my $MODEL_DEFAULT = $ENV{'JAWNOS_CODE_INDEX_MODEL'} // 'granite-embedding:278m';
my $FAKE_DIM = 64;
# Bumped when the chunk text changes shape. The due check and --report's stale
# compare it, so a new chunker re-chunks once (and reuses the vectors it already
# has) instead of being skipped forever on an unchanged tree.
my $CHUNKER = 3;

my $root = abs_path("$FindBin::Bin/..");
my ($build, $report, $query, $model, $db_path, $limit, $help, $json_out, $if_due, $batch, $fake, $repos_only, $quiet);
GetOptions(
	'build'        => \$build,
	'report'       => \$report,
	'query=s'      => \$query,
	'model=s'      => \$model,
	'db=s'         => \$db_path,
	'limit=i'      => \$limit,
	'if-due'       => \$if_due,
	'batch=i'      => \$batch,
	'fake-embed'   => \$fake,
	'repos=s'      => \$repos_only,
	'json'         => \$json_out,
	'quiet'        => \$quiet,
	'root=s'       => \$root,
	'help|h'       => \$help,
) or exit 2;

# Build progress goes to stderr (stderr is unbuffered): stdout stays the one
# JSON line callers parse, while a multi-minute embed is observable batch by
# batch instead of silent until the transaction at the end.
$| = 1;
sub progress {
	my ($msg) = @_;
	return if $quiet;
	print STDERR "[code_index] $msg\n";
}

if ($help || !($build || $report || (defined $query && length $query))) {
	print "usage: $0 --build [--model M] [--db PATH] [--if-due] [--batch N] [--fake-embed] [--quiet]\n"
		. "       [--repos termux-app,termux-api] [--root DIR]\n"
		. "       | --report [--db PATH] [--root DIR]\n"
		. "       | --query TEXT [--limit N] [--json] [--db PATH] [--root DIR]\n";
	exit 0;
}

$model //= $MODEL_DEFAULT;
$model = 'fake-bow-64' if $fake;
$limit //= 8;
$limit = 1 if $limit < 1;
$limit = 20 if $limit > 20;
$batch //= 32;
$batch = 1 if $batch < 1;
$batch = 256 if $batch > 256;

my @repos = find_repos($root);
if (defined $repos_only && length $repos_only) {
	my %want = map { $_ => 1 } split /,/, $repos_only;
	@repos = grep { $want{ $_->{'name'} } } @repos;
}

# One canonical index for every checkout and worktree of the app container:
# ~/jawnos-app/run/code_index.db. A per-checkout run/ split the cache into two
# files that drift stale separately. A standalone checkout keeps run/
# code_index.db beside itself; $JAWNOS_APP_CODE_INDEX_DB overrides both.
if (!defined $db_path) {
	if ($ENV{'JAWNOS_APP_CODE_INDEX_DB'}) {
		$db_path = $ENV{'JAWNOS_APP_CODE_INDEX_DB'};
	}
	else {
		my $container = $root;
		if ($container =~ m{/worktrees/[^/]+$}) {
			$container =~ s{/worktrees/[^/]+$}{};
		}
		elsif ($container =~ m{/termux-app$} && -d "$container/../termux-api") {
			$container =~ s{/termux-app$}{};
		}
		$db_path = "$container/run/code_index.db";
	}
}

my $json = JSON::PP->new->canonical;

# --- source fingerprint ------------------------------------------------------

# The fingerprint is the indexed source, not the checkout: every tracked source
# file's blob at HEAD (git ls-tree, filtered to AppLocators' source types) plus
# each dirty or untracked source file's content. A version bump in
# app/build.gradle, a docs edit, or a commit carrying only those leaves it
# unchanged, so --if-due can skip instead of walking three repos. Ignored build
# output (build/, .gradle/) never appears: --exclude-standard hides it from the
# dirty set and pruned_path is applied to the ignored set, so the fingerprint
# still covers exactly what collect_chunks reads.
sub source_fingerprint {
	my $fp = '';
	for my $r (@repos) {
		my $qdir = $r->{'dir'};
		$qdir =~ s/'/'\\''/g;
		if (open(my $fh, '-|', "git -C '$qdir' ls-tree -r --full-tree HEAD 2>/dev/null")) {
			my @lines = <$fh>;
			close $fh;
			for my $line (sort @lines) {
				chomp $line;
				my ($meta, $rel) = split /\t/, $line, 2;
				next unless defined $rel && indexed_path($rel);
				my ($mode, $type, $sha) = split / /, $meta;
				next unless defined $sha && $type eq 'blob';
				$fp .= "$r->{'name'}:$rel=$sha\n";
			}
		}
		# Porcelain names alone are not enough (an untracked file's name does not
		# change when its content does), so hash each modified/untracked source
		# file's contents. A deleted file hashes as DELETED.
		if (open(my $fh, '-|', "git -C '$qdir' ls-files -m -d -o --exclude-standard 2>/dev/null")) {
			my @paths = sort grep { length } map { $_ =~ s/\n\z//r } <$fh>;
			close $fh;
			for my $rel (@paths) {
				next unless indexed_path($rel);
				my $abs = "$r->{'dir'}/$rel";
				my $content = -f $abs ? (slurp($abs) // '') : 'DELETED';
				$fp .= "$r->{'name'}:dirty:$rel=" . text_hash($content) . "\n";
			}
		}
		# The walk does not honor .gitignore, only pruned_path: an ignored source
		# file outside build/ (or .gradle/) is still in the index, so its content
		# belongs in the fingerprint too.
		if (open(my $fh, '-|', "git -C '$qdir' ls-files -o -i --exclude-standard 2>/dev/null")) {
			my @paths = sort grep { length } map { $_ =~ s/\n\z//r } <$fh>;
			close $fh;
			for my $rel (@paths) {
				next unless indexed_path($rel) && !pruned_path($rel);
				my $abs = "$r->{'dir'}/$rel";
				next unless -f $abs;
				$fp .= "$r->{'name'}:ignored:$rel=" . text_hash(slurp($abs) // '') . "\n";
			}
		}
	}
	return sha256_hex($fp);
}

# --- embedding ---------------------------------------------------------------

sub normalize_vec {
	my ($vec) = @_;
	my $norm = 0;
	$norm += $_ * $_ for @$vec;
	$norm = sqrt($norm);
	if ($norm > 0) { $_ /= $norm for @$vec; }
	return $vec;
}

sub fake_embed {
	my ($texts) = @_;
	my @out;
	for my $text (@$texts) {
		my @vec = (0) x $FAKE_DIM;
		for my $word (words($text)) {
			my $h = unpack('V', substr(text_hash($word), 0, 4));
			$vec[$h % $FAKE_DIM] += 1;
		}
		push @out, normalize_vec(\@vec);
	}
	return { ok => 1, dim => $FAKE_DIM, embeddings => \@out };
}

sub ollama_embed {
	my ($texts) = @_;
	# JAWNOS_OLLAMA_EMBED_URL is the house's name for the same endpoint: honour
	# it so a bulk rebuild can be pointed at the dedicated embed hub (the house
	# setting is ollama_embed_url) instead of competing with the local daemon
	# the Guide and the agents share.
	my $url = $ENV{'JAWNOS_OLLAMA_URL'} // $ENV{'JAWNOS_OLLAMA_EMBED_URL'}
		// 'http://127.0.0.1:11434/api/embed';
	my $http = HTTP::Tiny->new(timeout => 300);
	my @out;
	for (my $i = 0; $i < @$texts; $i += $batch) {
		my $last = $i + $batch - 1 < $#$texts ? $i + $batch - 1 : $#$texts;
		my @slice = @{$texts}[$i .. $last];
		my $body = $json->encode({ model => $model, input => \@slice });
		my $res = $http->post($url, {
			headers => { 'Content-Type' => 'application/json' },
			content => $body,
		});
		unless ($res->{'success'}) {
			return { ok => 0, error => "embedding endpoint $url failed (HTTP $res->{'status'}): $res->{'content'}" };
		}
		my $decoded = eval { $json->decode($res->{'content'}) };
		unless (ref $decoded eq 'HASH' && ref $decoded->{'embeddings'} eq 'ARRAY'
			&& @{ $decoded->{'embeddings'} } == @slice) {
			return { ok => 0, error => "embedding endpoint returned no vectors for $model" };
		}
		push @out, @{ $decoded->{'embeddings'} };
	}
	my $dim = ref $out[0] eq 'ARRAY' ? scalar @{ $out[0] } : 0;
	return { ok => 0, error => 'the embedding service returned an empty vector' } unless $dim;
	for my $v (@out) {
		return { ok => 0, error => 'the embedding vectors have different widths' }
			unless ref $v eq 'ARRAY' && @$v == $dim;
	}
	return { ok => 1, dim => $dim, embeddings => \@out };
}

sub embed {
	my ($texts) = @_;
	# A fake-built index queries fake: the stored model name is the signal, so
	# `--query` needs no --fake-embed flag (and can never send fake-bow-64 to
	# a real endpoint by mistake).
	return fake_embed($texts) if $fake || $model eq 'fake-bow-64';
	return ollama_embed($texts);
}

# --- chunk collection ----------------------------------------------------------

sub collect_chunks {
	my @chunks;
	for my $repo (@repos) {
		for my $path (grep { indexed_path($_) } source_files($repo)) {
			my $rel = $path;
			$rel =~ s{^\Q$repo->{'dir'}\E/+}{};
			my $disp = "$repo->{'name'}/$rel";
			my $text = slurp($path) // next;
			push @chunks, @{ chunk_file($disp, $text) };
		}
	}
	return \@chunks;
}

# --- database ------------------------------------------------------------------

sub open_db {
	my ($path, $create) = @_;
	require DBI;
	my $dbh = DBI->connect("dbi:SQLite:dbname=$path", '', '', {
		RaiseError => 0, PrintError => 0, ReadOnly => ($create ? 0 : 1),
	});
	return undef unless $dbh;
	if ($create) {
		$dbh->do('create table if not exists chunk (id text primary key, path text, name text, kind text, start int, "end" int, words text, text_hash text, dim int, vector blob)');
		$dbh->do('create table if not exists meta (k text primary key, v text)');
		my $cols = $dbh->selectall_arrayref('pragma table_info(chunk)', { Slice => {} }) || [];
		unless (grep { ($_->{'name'} // '') eq 'words' } @$cols) {
			$dbh->do('alter table chunk add column words text');
		}
		eval {
			$dbh->do("create virtual table if not exists chunk_fts using fts5(id, path, name, words, tokenize='unicode61')");
			1;
		};
	}
	return $dbh;
}

sub fts_present {
	my ($dbh) = @_;
	return 0 unless $dbh;
	my $row = $dbh->selectrow_array(
		"select 1 from sqlite_master where type = 'table' and name = 'chunk_fts'");
	return $row ? 1 : 0;
}

# One build at a time per index file. app_build starts the refresh in the
# background, where a person can also run it by hand: the second build is a
# no-op, never a second writer to the same table.
sub index_lock {
	my ($path) = @_;
	require File::Basename;
	require File::Path;
	require Fcntl;
	my $dir = File::Basename::dirname($path);
	File::Path::make_path($dir) unless -d $dir;
	my $fh;
	open($fh, '>>', "$dir/code_index.lock") or return undef;
	return $fh if flock($fh, Fcntl::LOCK_EX() | Fcntl::LOCK_NB());
	close($fh);
	return 'busy';
}

sub do_build {
	my $started = time;
	my $lock = index_lock($db_path);
	unless (defined $lock) {
		print $json->encode({ ok => 0, error => "could not lock the index at $db_path" }), "\n";
		exit 1;
	}
	if (!ref $lock) {
		print $json->encode({ ok => 1, skipped => 1, reason => 'another index build is running', path => $db_path }), "\n";
		exit 0;
	}
	# The due check comes first: an unchanged tree must not pay for a walk of
	# three repos and a re-chunk (8-22s). The fingerprint covers only the files
	# the chunker reads, so app_build's version bump in app/build.gradle (or a
	# docs edit) leaves it unchanged.
	my $fp = source_fingerprint();
	if ($if_due && -f $db_path) {
		my $dbh = open_db($db_path, 0);
		if ($dbh) {
			my ($meta_model) = $dbh->selectrow_array('select v from meta where k = ?', undef, 'model');
			my ($meta_fp) = $dbh->selectrow_array('select v from meta where k = ?', undef, 'fingerprint');
			my ($meta_chunk) = $dbh->selectrow_array('select v from meta where k = ?', undef, 'chunker');
			$dbh->disconnect;
			if (defined $meta_model && $meta_model eq $model
				&& defined $meta_fp && $meta_fp eq $fp
				&& defined $meta_chunk && $meta_chunk eq $CHUNKER) {
				print $json->encode({ ok => 1, skipped => 1, reason => 'if-due: indexed source unchanged', path => $db_path }), "\n";
				exit 0;
			}
		}
	}
	progress("collecting chunks from " . join(', ', map { $_->{'name'} } @repos) . " ...");
	my $chunks = collect_chunks();
	progress(sprintf("collected %d chunks in %ds", scalar @$chunks, time - $started));
	unless (@$chunks) {
		print $json->encode({ ok => 0, error => 'no chunks to index' }), "\n";
		exit 1;
	}
	# run/ sits beside the primary termux-app checkout; create it on demand.
	require File::Path;
	require File::Basename;
	File::Path::make_path(File::Basename::dirname($db_path));

	my $dbh = open_db($db_path, 1);
	unless ($dbh) {
		print $json->encode({ ok => 0, error => "could not open the index database at $db_path" }), "\n";
		exit 1;
	}
	my %existing;
	my %by_hash;
	my $rows = $dbh->selectall_arrayref('select id, text_hash, dim, vector from chunk', { Slice => {} });
	for my $row (@{$rows || []}) {
		next unless defined $row->{'vector'} && length $row->{'vector'};
		$existing{ $row->{'id'} } = $row;
		$by_hash{ $row->{'text_hash'} } //= $row
			if defined $row->{'text_hash'} && length $row->{'text_hash'};
	}
	my ($meta_model) = $dbh->selectrow_array('select v from meta where k = ?', undef, 'model');
	if (defined $meta_model && length $meta_model && $meta_model ne $model) {
		%existing = ();
	}
	my (@need, @texts);
	for my $i (0 .. $#$chunks) {
		my $hash = text_hash($chunks->[$i]{'text'});
		$chunks->[$i]{'hash'} = $hash;
		my $old = $existing{ $chunks->[$i]{'id'} };
		my $legacy = $chunks->[$i]{'legacy_hash'} // '';
		# Same row with the same text is the usual case. The others are a row
		# hashed under the old line-number header (an index built before the
		# header changed shape) and a chunk of another id holding exactly this
		# text (a duplicate-named method whose line moved, which re-keys its id).
		my $reuse;
		if ($old && ($old->{'text_hash'} // '') eq $hash) { $reuse = $old }
		elsif ($old && length $legacy && ($old->{'text_hash'} // '') eq $legacy) { $reuse = $old }
		elsif (length $legacy && $by_hash{$legacy}) { $reuse = $by_hash{$legacy} }
		else { $reuse = $by_hash{$hash} }
		if ($reuse) {
			$chunks->[$i]{'vector'} = $reuse->{'vector'};
			$chunks->[$i]{'dim'} = $reuse->{'dim'};
		}
		else {
			push @need, $i;
			push @texts, $chunks->[$i]{'text'};
		}
	}
	my ($old_dim) = $dbh->selectrow_array('select v from meta where k = ?', undef, 'dim');
	my $dim = int($old_dim // 0);
	progress(sprintf("embedding %d of %d chunks (%d reused, model %s)", scalar @need, scalar @$chunks, scalar @$chunks - scalar @need, $model)) if @need;
	if (@need) {
		# Embed the delta in batches. Reuse is only valid at the width the
		# embedder returns: if a reused vector disagrees, discard the cache
		# and re-embed everything once (the house rule in CodeIndex.pm).
		my $restarted = 0;
		EMBED: while (1) {
			for (my $i = 0; $i < @texts; $i += $batch) {
				my $last = $i + $batch - 1 < $#texts ? $i + $batch - 1 : $#texts;
				my @slice = @texts[$i .. $last];
				progress(sprintf("embedding %d/%d chunks (batch %d/%d, dim %s, %ds elapsed)",
					$last + 1, scalar @texts, int($i / $batch) + 1, int((@texts + $batch - 1) / $batch), $dim || '?', time - $started));
				my $emb = embed(\@slice);
				unless (ref $emb eq 'HASH' && $emb->{'ok'}) {
					$dbh->disconnect;
					print $json->encode({ ok => 0, error => $emb->{'error'} // 'the embedding call failed', path => $db_path }), "\n";
					exit 1;
				}
				$dim = $emb->{'dim'} // $dim;
				if (!$restarted && $dim) {
					my $mismatch = 0;
					for my $c (@$chunks) {
						next unless defined $c->{'vector'};
						$mismatch = 1 if int($c->{'dim'} // 0) != $dim;
						last if $mismatch;
					}
					if ($mismatch) {
						progress("reused-vector width mismatch (dim $dim): discarding cache, re-embedding all chunks");
						for my $c (@$chunks) { delete $c->{'vector'}; delete $c->{'dim'}; }
						@need = 0 .. $#$chunks;
						@texts = map { $_->{'text'} } @$chunks;
						$restarted = 1;
						next EMBED;
					}
				}
				for my $k (0 .. $#slice) {
					my $idx = $need[$i + $k];
					next unless defined $idx;
					my @vec = map { 0 + $_ } @{ $emb->{'embeddings'}[$k] || [] };
					normalize_vec(\@vec);
					$chunks->[$idx]{'vector'} = pack('f*', @vec);
					$chunks->[$idx]{'dim'} = scalar @vec;
					$dim ||= scalar @vec;
				}
			}
			last EMBED;
		}
	}
	progress(sprintf("writing %d chunks to %s ...", scalar @$chunks, $db_path));
	$dbh->begin_work;
	$dbh->do('delete from chunk');
	my $ins = $dbh->prepare('insert or replace into chunk (id, path, name, kind, start, "end", words, text_hash, dim, vector) values (?,?,?,?,?,?,?,?,?,?)');
	my $n = 0;
	my @written;
	for my $c (@$chunks) {
		my $vec = $c->{'vector'};
		next unless defined $vec && length $vec;
		$ins->execute($c->{'id'}, $c->{'path'}, $c->{'name'}, $c->{'kind'}, $c->{'start'}, $c->{'end'}, $c->{'words'}, $c->{'hash'}, $c->{'dim'} // 0, $vec);
		push @written, $c;
		$n++;
	}
	$ins->finish;
	my $fts = 0;
	if (defined $dbh->do('delete from chunk_fts')) {
		my $fins = $dbh->prepare('insert into chunk_fts (id, path, name, words) values (?,?,?,?)');
		if ($fins) {
			$fts = 1;
			for my $c (@written) {
				unless ($fins->execute($c->{'id'}, $c->{'path'}, $c->{'name'}, $c->{'words'} // '')) {
					$fts = 0;
					last;
				}
			}
			$fins->finish;
		}
	}
	my %meta = (
		model => $model, count => $n, dim => $dim, fingerprint => $fp,
		chunker => $CHUNKER,
		repos => join(',', map { $_->{'name'} } @repos),
		built_at => time, fts => $fts, fake => ($fake ? 1 : 0),
	);
	for my $k (sort keys %meta) {
		$dbh->do('insert or replace into meta (k,v) values (?,?)', undef, $k, $meta{$k});
	}
	$dbh->commit;
	$dbh->disconnect;
	print $json->encode({
		ok => 1, path => $db_path, model => $model, count => $n,
		embedded => scalar @need, dim => $dim, seconds => time - $started,
		fingerprint => $fp, fts => $fts, fake => ($fake ? 1 : 0),
	}), "\n";
	exit 0;
}

sub do_report {
	my $dbh = open_db($db_path, 0);
	unless ($dbh) {
		print $json->encode({ ok => 0, path => $db_path, error => 'not built' }), "\n";
		exit 1;
	}
	my $meta = $dbh->selectall_arrayref('select k, v from meta', { Slice => {} }) || [];
	my %m = map { $_->{'k'} => $_->{'v'} } @$meta;
	my ($count) = $dbh->selectrow_array('select count(*) from chunk');
	my $fts_table = fts_present($dbh);
	$dbh->disconnect;
	my %out = (ok => 1, path => $db_path, %m, chunks => ($count + 0), fts_table => $fts_table);
	$out{'stale'} = ((($out{'fingerprint'} // '') ne source_fingerprint())
		|| (($out{'chunker'} // '') ne $CHUNKER)) ? 1 : 0;
	print $json->encode(\%out), "\n";
	exit 0;
}

sub lexical_score {
	my ($terms, $words_str, $path, $name) = @_;
	return 0 unless @$terms;
	my %have;
	$have{$_} = 1 for words(join(' ', grep { defined } $words_str, $path, $name));
	my $hit = 0;
	for my $term (@$terms) { $hit++ if $have{$term}; }
	return $hit / scalar @$terms;
}

sub do_query {
	my $dbh = open_db($db_path, 0);
	unless ($dbh) {
		my $err = { ok => 0, error => 'the code index is not built (perl scripts/code_index.pl --build)' };
		print $json_out ? ($json->encode($err) . "\n") : "code_index: $err->{'error'}\n";
		exit 1;
	}
	my $meta = $dbh->selectall_arrayref('select k, v from meta', { Slice => {} }) || [];
	my %m = map { $_->{'k'} => $_->{'v'} } @$meta;
	my $index_model = $m{'model'} // $model;
	my @terms = query_terms($query);
	my $fts_match = '';
	for my $t (@terms) {
		next unless $t =~ /^[a-z0-9_]+$/ && length $t >= 2;
		$fts_match .= length $fts_match ? ' OR ' : '';
		$fts_match .= '"' . $t . '"';
	}
	my %bm25;
	if (fts_present($dbh) && length $fts_match) {
		my $frows = $dbh->selectall_arrayref(
			'select id, bm25(chunk_fts) as rank from chunk_fts where chunk_fts match ?',
			{ Slice => {} }, $fts_match) || [];
		for my $f (@$frows) {
			next unless defined $f->{'id'} && defined $f->{'rank'};
			my $v = -$f->{'rank'};
			$bm25{ $f->{'id'} } = $v if !exists $bm25{ $f->{'id'} } || $v > $bm25{ $f->{'id'} };
		}
	}
	my $cols = $dbh->selectall_arrayref('pragma table_info(chunk)', { Slice => {} }) || [];
	my $has_words = grep { ($_->{'name'} // '') eq 'words' } @$cols;
	my $sql = 'select id, path, name, kind, start, "end"' . ($has_words ? ', words' : '') . ', dim, vector from chunk';
	my $rows = $dbh->selectall_arrayref($sql, { Slice => {} }) || [];
	$dbh->disconnect;
	unless (@$rows) {
		my $err = { ok => 0, error => 'the code index is empty' };
		print $json_out ? ($json->encode($err) . "\n") : "code_index: $err->{'error'}\n";
		exit 1;
	}
	# A fake index embeds with the fake model whatever --model the caller asks.
	my $saved_model = $model;
	$model = $index_model;
	my $emb = embed([$query]);
	$model = $saved_model;
	unless (ref $emb eq 'HASH' && $emb->{'ok'}) {
		my $err = { ok => 0, error => $emb->{'error'} // 'the embedding call failed' };
		print $json_out ? ($json->encode($err) . "\n") : "code_index: $err->{'error'}\n";
		exit 1;
	}
	my @qvec = map { 0 + $_ } @{ $emb->{'embeddings'}[0] || [] };
	unless (@qvec) {
		my $err = { ok => 0, error => 'the query embedding is empty' };
		print $json_out ? ($json->encode($err) . "\n") : "code_index: $err->{'error'}\n";
		exit 1;
	}
	normalize_vec(\@qvec);
	my ($bm_min, $bm_max);
	if (%bm25) {
		$bm_min = $bm_max = (values %bm25)[0];
		for my $v (values %bm25) { $bm_min = $v if $v < $bm_min; $bm_max = $v if $v > $bm_max; }
	}
	my $hybrid = length $fts_match ? 1 : 0;
	my @scored;
	for my $row (@$rows) {
		my @vec = unpack('f*', $row->{'vector'} // '');
		next unless @vec && @vec == @qvec;
		my $dot = 0;
		$dot += $vec[$_] * $qvec[$_] for 0 .. $#qvec;
		my $lex = lexical_score(\@terms, $row->{'words'}, $row->{'path'}, $row->{'name'});
		my $score;
		if ($hybrid) {
			my $fts_norm = 0;
			if (defined $bm_max && exists $bm25{ $row->{'id'} }) {
				$fts_norm = ($bm_max > $bm_min) ? ($bm25{ $row->{'id'} } - $bm_min) / ($bm_max - $bm_min) : 1;
			}
			$score = 0.6 * $dot + 0.2 * $lex + 0.2 * $fts_norm;
		}
		else {
			$score = 0.75 * $dot + 0.25 * $lex;
		}
		push @scored, {
			id => $row->{'id'}, path => $row->{'path'}, name => $row->{'name'},
			kind => $row->{'kind'}, start => $row->{'start'} + 0, end => $row->{'end'} + 0,
			score => $score + 0,
		};
	}
	@scored = sort { $b->{'score'} <=> $a->{'score'} || $a->{'id'} cmp $b->{'id'} } @scored;
	my (@kept, %per_path);
	for my $row (@scored) {
		next if ($per_path{ $row->{'path'} } // 0) >= 4;
		$per_path{ $row->{'path'} }++;
		push @kept, $row;
		last if @kept >= $limit;
	}
	my $result = {
		ok => 1, model => $index_model, dim => scalar @qvec,
		fake => (($m{'fake'} // 0) ? 1 : 0), matches => \@kept,
	};
	warn "code_index: index is stale (run perl scripts/code_index.pl --build --if-due)\n"
		if (($m{'fingerprint'} // '') ne source_fingerprint());
	if ($json_out) {
		print $json->encode($result), "\n";
	}
	else {
		for my $r (@kept) {
			printf "%s:%d-%d\t%s\t%s\t%.4f\n",
				$r->{'path'}, $r->{'start'}, $r->{'end'}, $r->{'kind'}, $r->{'name'}, $r->{'score'};
		}
	}
	exit(@kept ? 0 : 1);
}

if ($build)   { do_build(); }
if ($report)  { do_report(); }
do_query();
