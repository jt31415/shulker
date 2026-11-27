# Results

Summary of the benchmark runs. The benchmarks also write full reports here (`corpus.md`,
`delta.md`), but those name the test worlds, so they're kept out of git; run the commands in the
top-level README to regenerate them.

## Full chunks, cross-world

Five vanilla overworlds, up to ~1,300 sampled chunks each. Every world is tested with a prior
(and a zstd dictionary) trained only on the *other four*, which is what a shipped prior faces.
Block IDs come from the full 32k-state registry. Every chunk was round-tripped exactly.

| Method | Mean bytes / chunk | vs zlib | p99 | Encode / decode (Mblocks/s) |
|---|---:|---:|---:|---:|
| vanilla packed + zlib 6 | 3,848 | 100% | 6,833 | 110 / 743 |
| vanilla packed + zstd 19 + dict | 3,434 | 89.2% | 6,148 | 18 / 879 |
| shulker, original spec (basic contexts), no prior | 2,426 | 63.0% | 3,689 | 104 / 90 |
| + prior | 2,339 | 60.8% | 3,519 | 72 / 79 |
| + rich flag contexts | 2,213 | 57.5% | 3,348 | 31 / 35 |
| + (below, prediction) tables | 2,111 | 54.9% | 3,178 | 30 / 31 |
| **+ neighbor candidates (defaults)** | **1,667** | **43.3%** | **2,658** | 33 / 32 |
| defaults, no prior | 1,821 | 47.3% | 2,881 | 33 / 31 |

At 33 Mblocks/s, a 384-high chunk takes ~3 ms on one thread, in either direction.

The default prior is about 145 KB (65 KB deflated). Sweeping its strength (cap 128–8192), the
adaptation shifts and the class count (32–128) moved results by under 1%.

Where the bits go (one held-out world, defaults, primed, ~1.4 KB per chunk):
- hit flags 27%
- miss flags 47%
- neighbor candidates 15%
- frequency tables 11%

The flags are the obvious next target, for example by mixing several flag models.

## Chunk changes and dedup

**Real pairs** (a test world's months-old backup vs its current state; 3,314 chunks present in both):
- 50.8% were byte-identical, which a 16-byte hash dedups.
- The changed ones averaged 92 changed blocks.
- Payloads: shulker delta **65 B**, full shulker 1,455 B, zstd 19 with the old version as
  dictionary 366 B.

**Synthetic clustered player edits:**

| Edits | Shulker delta | zstd 19 with old as dict |
|---:|---:|---:|
| 1 | 8 B | 60 B |
| 10 | 29 B | 280 B |
| 100 | 145 B | 785 B |
| 1,000 | 676 B | 1,665 B |

`ChunkHash` takes about 0.15 ms per chunk.
