# shulker

Lossless, context-modeled compressor for Minecraft chunk block data (block-state IDs only),
as an importable Java library, plus benchmarks.

**Optimization target:** many SMP clients send the chunks they see to a separate server over
the network, so what matters is **bytes per packet**. Shared data shipped once (the prior) is
free. Every payload decodes on its own, so clients can send in parallel and out of order.
Only vanilla behaviour is assumed.

- `shulker-codec/` — the library: package `dev.jt314.shulker.codec`. **No dependencies**,
  Java 21 bytecode, meant to be shaded into a mod.
- `shulker-bench/` — Anvil/NBT reader, baselines, benchmarks (`dev.jt314.shulker.bench`).
  `src/main/resources/registry-26.2.txt` is the vanilla 26.2 block-state registry
  (32,366 states, canonical strings in ID order) generated from the server jar's data reports.
- `data/` (not in git) — local copies of test worlds: `data/corpus/<world>/` holds region files of
  vanilla-generated overworlds, and an older backup of one of them supplies real chunk-change pairs.
- `results/` — `README.md` summarizes all results. The generated reports (`corpus.md`,
  `delta.md`, `archive-v1/`) name the test worlds, so they're kept out of git.

## Library API

```java
// Once, at startup: the block-state registry in ID order, as canonical strings
// ("minecraft:oak_stairs[facing=north,half=bottom,shape=straight,waterlogged=false]",
// properties sorted by key). Air states are detected by name.
Palette palette = Palette.of(stateStrings);

// Shipped prior (any palette/version it was trained on; states are matched by name).
PreparedPrior prior = CodecPrior.fromBytes(priorBytes).prepare(palette);   // share across threads

ShulkerCodec codec = new ShulkerCodec(prior);          // one per thread; or new ShulkerCodec(palette, Options.defaults())
byte[] packet = codec.encode(blocks);                  // blocks[(y*16 + z)*16 + x], length = height*256
int[] back    = codec.decode(packet, height);

// Chunk changed and the receiver holds the previous version:
byte[] change = codec.encodeDelta(prev, cur);          // never much larger than encode(cur)
int[] cur2    = codec.decodeDelta(prev, change);

// Dedup: 128-bit content hash, independent of palette numbering (and per-section hashes).
long[] h = ChunkHash.of(palette, blocks);
long[][] perSection = ChunkHash.sections(palette, blocks);

// Training a prior (offline, from sample chunks of any worlds):
PriorTrainer t = new PriorTrainer(palette, Options.defaults());
for (int[] chunk : samples) t.add(chunk);              // trainers can be merged across threads
byte[] priorBytes = t.build(512).toBytes();
```

Payloads have no header. The caller frames the packet (coordinates, dimension, height, and
which prior or version is in use), and tells a full payload apart from a delta.

Robustness and limits:
- Chunks with more than 1,024 distinct states switch to a linear-time fallback, so an
  adversarial chunk can't make encoding quadratic.
- IDs are checked against the palette.
- The codec's output is deterministic for a given (palette, prior, input). Encoder and decoder
  must use the same prior bytes and an equivalent palette.

## How it codes

```mermaid
flowchart TD
    subgraph CHUNK["Per payload"]
        A["encode(blocks)"] --> B{"More than 1024<br/>distinct states?"}
        B -- yes --> FB["Mode bit = 1<br/>Fallback: basic flags,<br/>misses as a uniform index"]
        B -- no --> C["Mode bit = 0"]
        C --> D{"Prior?"}
        D -- yes --> E["Load from prior: flag + candidate probabilities,<br/>order-0 table; context tables on first use"]
        D -- no --> F["Start empty: probabilities 50%,<br/>no symbols known"]
    end

    E --> L
    F --> L

    subgraph BLOCK["Per block, in order y then z then x"]
        L["Neighbors already coded: below b, west w, north n<br/>+ 11 more (ne, nw, lower layer, two back)<br/>outside the chunk = BOUNDARY"]
        L --> P["Prediction = majority of b, w, n<br/>ignoring BOUNDARY; ties go to below"]
        P --> PQ{"Any usable<br/>neighbor?"}
        PQ -- "no" --> CAND
        PQ -- yes --> FC["Flag context = agreement pattern (5)<br/>x prediction class (32: other, air, top blocks)<br/>x misses among b/w/n (3)<br/>x how many of the 11 others disagree (4)"]
        FC --> FLAG{"Block == prediction?"}
        FLAG -- "hit" --> HIT["Code 0 with the adaptive binary model"]
        FLAG -- "miss" --> MISS["Code 1; exclude the prediction"]

        MISS --> CAND["Candidates: distinct values of the 14 neighbors,<br/>ranked by how many neighbors hold them (up to 4)"]
        CAND --> CQ{"Next candidate<br/>== block?"}
        CQ -- "yes (about 90% of misses)" --> CHIT["Code 0 with the candidate model<br/>(rank x support x which neighbor)"]
        CQ -- "no" --> CNO["Code 1, exclude it"]
        CNO --> CQ
        CNO -- "list exhausted" --> PAIR{"In the (below, prediction)<br/>table?"}
        PAIR -- yes --> CODE2["Code from that table"]
        PAIR -- no --> E2["ESCAPE, exclude its symbols"]
        E2 --> BEL{"In the below table?"}
        BEL -- yes --> CODE1["Code from that table"]
        BEL -- no --> E1["ESCAPE, exclude its symbols"]
        E1 --> O0{"In the order-0 table?"}
        O0 -- yes --> CODE0["Code from it"]
        O0 -- no --> RAW["Code its rank among states<br/>not yet known (uniform)"]
        CODE2 --> UPD["Update pair, below and<br/>order-0 tables"]
        CODE1 --> UPD
        CODE0 --> UPD
        RAW --> UPD
    end

    HIT --> NEXT{"More blocks?"}
    CHIT --> NEXT
    UPD --> NEXT
    NEXT -- yes --> L
    NEXT -- no --> OUT["Flush the range coder,<br/>strip leading and trailing zero bytes"]
    FB --> OUT
```

Details:
- **Binary models** (flags and candidates) keep a 31-bit probability coded at 16-bit precision.
  The adaptation shift starts at 1 and grows with log2(count) up to 6, so a fresh model learns
  quickly and a near-certain "yes" costs almost nothing. 12-bit probabilities with a fixed
  shift of 5 charge at least 0.011 bits per hit. With the basic contexts, though, the change
  roughly broke even (62.2% vs 61.8% of zlib on one test world), since slower steady-state
  adaptation offsets it.
- **Frequency tables** add 32 per occurrence, add 32 to the escape count for each new symbol
  (PPM method C), and halve once the total passes 2^16. Each level excludes everything the
  previous levels already ruled out.
- **Entropy coder:** an LZMA-style range coder, decoded in forward order.
- **Delta payloads:**
  - One "changed?" flag per block. Its context is how many of b/w/n changed, × whether the old
    block is air.
  - A changed block is predicted from its new neighbors (with the old value excluded), then goes
    through the same candidate and table stages.
  - The encoder also tries a full encoding and sends whichever is smaller, at a cost of one
    near-free bit.
- **Priors** hold initial probabilities and counts for every binary context, the prediction
  classes, and the frequency tables. They're keyed by state name and scaled to a total of 512
  per table, so a chunk's own statistics take over quickly.
- **Decoding** runs the same flow, reading each decision instead of writing it.

## Results

Measured on five vanilla overworlds, each tested with a prior trained only on the other four:

- **Full chunks:** 1,667 B per chunk on average, 43% of vanilla packed + zlib (3,848 B) and
  well under zstd 19 with a dictionary (3,434 B). Encoding and decoding take about 3 ms per
  chunk on one thread.
- **Changes:** about half of real chunks were unchanged between two snapshots, so a hash
  check skips them. Changed chunks average a 65 B delta, and a single edit costs 8 B.

Full tables, the cost breakdown and the parameter sweeps are in
[`results/README.md`](results/README.md).

## Running

```sh
mvn -q package
JAR=shulker-bench/target/shulker-bench.jar
java -cp $JAR dev.jt314.shulker.bench.SelfTest                         # synthetic round-trips: full, delta, foreign palettes, hashes
java --enable-native-access=ALL-UNNAMED -Xmx20g -jar $JAR corpus      # cross-world -> results/corpus.md
     [--per-world 2000] [--prior-cap 512] [--shifts 1,6] [--classes 32] [--only <variant substring>]
java --enable-native-access=ALL-UNNAMED -Xmx20g -jar $JAR delta --old <old backup dir> --new data/corpus/<world>  # changes + hashing -> results/delta.md
java -Dshulker.stats=true -Xmx20g -jar $JAR breakdown --test <world>      # cost per component
java -Xmx8g -jar $JAR analyze --world data/corpus/<world>              # how often misses match a neighbor
java --enable-native-access=ALL-UNNAMED -jar $JAR world [--region <dir>] [--dim overworld|nether]  # single-world run
```
