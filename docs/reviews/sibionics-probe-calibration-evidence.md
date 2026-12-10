# Automatic Sibionics probe calibration

The split labels in PR #408 carry a 14-character AI (21) probe code. The old
setup retained only the 8-character identity prefix for sensitivity decoding,
so both observed labels used the SIBIONICS2 fallback of 1.44.

## Official binary evidence

Source: `GS3_01.01.00.18/lib/arm64-v8a/libnative-sensitivity-v110.so`, also
byte-identical in the locally available `SIBIONICSGS3` split APK.
SHA-256: `9b176c18d4346c04cc1e55fec29c5e892b72ec136f5a8bbf4bfe1c43a84109fe`.
Exported `connect_decode(char*, char*, int&, char*)` at ELF address `0x15bd4`;
`SensitivityEncrypt::sens_decode` at `0x19084`, `batchnum_decode` at `0x17d54`,
and `serialnum_decode` at `0x1899c`.

The original ARM64 instructions were executed with Unicorn, resolving ELF
relocations and providing guest memory, allocation, TLS, and libc operations.
The calibration functions themselves were neither replaced nor mocked.

| Probe | Native batch | Native sensitivity | Native serial suffix | Application sensitivity |
| --- | --- | ---: | --- | ---: |
| EU2VCZUQPSHD5Q | 260201 | 173 | KW78 | 1.73 |
| 145TUMXYK4S46V | 250651 | 175 | CU24 | 1.75 |
| XPT1EEX2NRU16U | 251212 | 126 | HF20 | 1.26 |

The first two batch/suffix outputs match the printed serials
`P2260201675KKW78` and `P2250651231GCU24`. Their native sensitivities divided
by 100 agree with the independently established P-format calibration decoder.
These are dimensionless calibration coefficients; no mg/dL/mmol conversion or
native storage format changes.

The Kotlin port preserves the native version discriminator, outer checksum,
sensitivity bit permutation and inner checksum. It also requires valid batch
and serial checksums. The native outer wrapper ignores component failures:
`J45TUMXYK4S46V` returns success with sensitivity 239 but an empty batch. Kotlin
rejects that incomplete decode. Of 868 single-character substitutions across
the two observed probes, native rejects 865 and reports success for three with
invalid batch output; Kotlin rejects all 868.

`Common/src/test/resources/sibionics/probe-sensitivity-native.tsv` contains
73 valid outputs from the original binary: the three observed codes and 70 generated
code vectors spanning sensitivity 0.80–2.50. Synthetic vectors test conformance;
they are not additional physical sensor observations.

To reproduce a row with a locally obtained copy of that exact library:

```sh
python3 -m venv /path/to/oracle-venv
/path/to/oracle-venv/bin/pip install unicorn==2.1.4 pyelftools==0.32
/path/to/oracle-venv/bin/python tools/sibionics-probe-oracle.py \
  --library /path/to/libnative-sensitivity-v110.so \
  EU2VCZUQPSHD5Q 145TUMXYK4S46V XPT1EEX2NRU16U J45TUMXYK4S46V
```

The binary is not redistributed. The harness is an analysis tool, not shipped
application code. Its outputs verify factory-code decoding, not end-to-end
BLE or glucose-display agreement with a live official app.

The two observed printed P2 serials are also supported through the existing
P-format short-code decoder: `("1" + serial.dropLast(1)).takeLast(11).take(8)`
gives `0201675K` and `0651231G`, respectively, and the same 1.73 / 1.75 values.
The current-probe entry accepts these only inside a validated complete GS1 label;
an unframed transmitter connection serial cannot stand in for probe calibration.

## Setup and continuation

Only validated SIBIONICS2 QR labels use this decoder. The full probe is stored
separately from sensor identity and the legacy short code; sensor aliases and
BLE matching retain their existing meanings. Existing explicit user sensitivity
overrides still win. Unrecognized codes retain the previous fallback behavior.

The SIBIONICS2 sensor detail page now includes a current-probe scan, gallery and
paste entry. Explicitly binding or correcting this wear preserves its transmitter
record, start time, cursor and source journal. First binding an unknown probe code
does not establish a new wear; the separate setup path still treats a known probe
identity changing as a new probe, even if its decoded coefficient is unchanged.

Old installations did not retain the full code, so those records need a rescan.
A rescan updates an active callback, including one retained under a BLE alias.
When the effective sensitivity changes, the old stream is closed and the existing
startup recovery path rebuilds exact continuation from the local journal, or
requests contiguous replay from index 1 if inputs are missing. It cannot continue
at a mid-life index with freshly reset algorithm state. No printed-serial prompt
or hardcoded probe-to-value lookup is involved.

## Gallery and wear isolation review — 2026-12-07

### Gallery recognition

The camera uses ML Kit, while gallery images use ZXing 3.5.4. ZXing's Data
Matrix detector starts its rectangle search around the image centre. A generated
packaging photo with a valid Data Matrix in a corner and adjacent label text
failed the old gallery decoder; the same regression test passes after this fix.
The original user's failing photograph was not available for this review.

The gallery decoder now tries bounded, overlapping regions across the image,
with quiet borders, rotations and the existing resolution/memory limits. It
retains full-frame QR and one-dimensional barcode recognition. Probe entry also
supplies a pure probe-code validator, so an unrelated barcode in the same photo
does not hide a valid probe label. The original payload and GS1 separators are
preserved; image recognition never substitutes a sensitivity value. Tests cover
corner placement, rotated and slightly tilted JPEG packaging photos, multiple
codes, and the previous centred/large/corrupt/revoked-URI cases.

### Which history changes

The existing rebuild reads the active `SibionicsSampleJournal`, not every Room
row belonging to a reusable transmitter. `archiveBeforeRestart()` preserves the
previous wear's journal in a separate file. Rebuilt readings replace only that
sensor's supplied timestamp buckets through
`HistoryRepository.storeReadingsReplacingSensorBuckets`; archived journals are
not replayed by the current-probe action.

Consequently, changing the effective coefficient rebuilds available, contiguous
raw history for the current confirmed wear as well as its continuation. It is
not limited to future readings, and it does not intentionally revise every old
probe using the same transmitter. Missing or ambiguous inputs retain existing
glucose values. An explicit manual sensitivity override continues to take
precedence; recording a factory code does not silently remove that override.

There was nevertheless a timing risk: a newly entered probe code could update
the calculator and replay the still-active old journal before BLE had detected
a physical probe change. The detail-page confirmation deliberately bypassed
the setup flow's probe-identity restart. This is evidence of an unsafe path,
not evidence that the user's archived glucose has already been corrupted.

### Updated adoption and recovery

* A different current-probe code is saved as pending intent, without changing
  the running coefficients or checkpoint. A fresh live sample after entry must
  pass the existing manufacturer session policy first. Its index/time origin
  must agree with the current wear before the code is activated. A code entered
  before an as-yet-undetected restart survives the old wear's archive and may
  bind to that newly observed wear. A code predating a later wear's start cannot
  silently apply to that later wear. A stale confirmation dialog is rejected.
* Live BLE evidence verifies the wear's time/index boundary, not the physical
  packaging's identity. The user must still confirm that the scanned packaging
  belongs to the worn probe. Re-entering the already active code is idempotent.
* Rebuilds and checkpoint recovery validate every journal sample's variant,
  index-derived origin, timestamp order and wear boundary. Mixed old/new or
  unknown-wear inputs withhold replacement and surface that status. Empty or
  incomplete journals retain the existing contiguous backfill path.
* A persisted rebuild marker survives process death, including with the stock
  algorithm. Completion requires Room replacement and native mirroring for the
  same wear/code. Generation/scope checks prevent an older job from marking a
  later QR revision complete. Pending QR intent likewise survives app restart.
* The status page distinguishes pending code, saved active code, actual runtime
  sensitivity, recovery and completed local rebuild. It does not claim adoption
  merely because decoding or saving succeeded.

The Room integration regression uses two wears of the same transmitter plus
another transmitter. After replay with a changed sensitivity, current-wear
values change; old-wear rows, the archived source file and the other
transmitter's rows remain unchanged. Persistence tests cover a scan before BLE
restart detection, stale dialogs, future-wear rejection, crash/restart intent,
invalid codes and manual overrides. These are automated/offline validations;
gallery picker behaviour and BLE continuation on the user's phone still need
device validation. No unbind, physical reset/end-wear command, UTC shift or
glucose-history migration is introduced. Editing an ended wear's QR is not
provided by the current-probe action.

## Explicit acquisition identity — 2026-12-10

The shared `CgmProvenanceStore` now separates devices, physical wear sessions,
observed QR inputs, immutable parameter configurations and raw sample identities.
SQLite foreign keys check device/wear and wear/parameter associations; triggers
make QR/configuration versions and original sample epochs immutable. The catalog
also runs on Wear, which has no Room. Room v33 adds nullable references to this
catalog; application checks protect those cross-database references.

Both Anytime and Sibionics capture evidence after their existing manufacturer
session checks. They retain separate lifecycle policies. A QR change alone does
not establish a physical restart. Sibionics setup now uses the same pending-QR /
fresh-live adoption path as its current-probe editor. Learning a packaging-derived
canonical name preserves the known wear UUID, clock and original journal key;
ordinary reconnects and app restarts keep using that same journal. A confirmed
physical restart archives the old inputs and rotates the wear UUID.

Sibionics also invalidates calibration encoded in an old printed short code on
physical replacement. Clearing only the full `probeCode` was insufficient for
P2 labels whose retained short code decodes a sensitivity. Pairing/storage identity
is retained; the new wear uses the variant's explicit fallback until a valid new
probe code is adopted. Manual overrides remain per-wear. A validated GS1 printed
probe serial can pass the internal adoption path without relaxing public rejection
of bare transmitter connection serials.

Computed writes carry an immutable envelope containing sample/device/wear/QR /
parameter references. Async Room writes do not query whichever QR happens to be
current when the coroutine runs. Rebuilds check both the manufacturer's time/index
boundary and any explicit foreign-wear sample evidence before installing a live
calculator. The catalog keeps earlier calculation revisions when an authorized
same-wear recompute changes a value/version.

Unknown legacy Room records are not retroactively classified from today's QR,
current coefficients, current native shell clock, or nearest wear-start lookup.
Samples received before a live session can be confirmed likewise remain unknown
unless an explicitly confirmed current-wear replay supplies sufficient evidence.
This deliberately does not promise to reconstruct missing historical calibration
versions. A physical packaging match still requires user confirmation: BLE proves
the session's time/index origin, not a label's ownership.

### Existing aligned history

The 32→33 migration adds five nullable text columns only. It does not re-anchor,
round, recalibrate, retag, delete or reinsert glucose/display/journal rows. All
committed earlier schemas, including the divergent Clone test builds, have an
additive migration path; existing compatibility columns are guarded before ALTER.

The write reconciliation retains original source aliases, row IDs, first arrival,
epochs and values for unbound legacy rows and unapproved duplicate/overlap writes.
An ambiguous alias or a different timestamp within an occupied CGM minute does
not authorize moving an aligned record. A confirmed same-wear QR/history revision
can replace values at the exact existing epoch while retaining identity. Display
invalidation remains restricted to the existing explicit revision behavior.
Native mirroring uses the reconciled readings; unknown or foreign-wear historical
calculations are not written into the current native stream. On Wear, proven empty
native slots can be filled, while existing slots require explicit revision at their
original second. No physical reset, unbind or fixed UTC offset is introduced.

### Health Connect and export

The local HC source index upgrades additively to v2. Old source/client/health IDs,
epochs and candidate wear metadata remain stored. Legacy time-only associations
for reusable CGMs are presented as unknown; new associations use the explicitly
bound stored sample, including a value match. Source UID and device labels retain
their existing meanings. No remote HC record is moved or recreated by migration.

Health export manifest v0.5.0 adds separate referenced-device, wear, QR, parameter
and sample JSONL catalogs. Each glucose row uses its saved references. No current
driver configuration is substituted for an old row. The per-record schema remains
v0.1.0 with optional source references. QR catalogs omit full contents and Bluetooth
addresses; configuration snapshots distinguish actual coefficients, default/manual
inputs and unconfirmed QR ownership. Imported references with no local catalog
remain unresolved/unknown. Catalog scope is the selected exported glucose records,
not all protocol telemetry.

Regression coverage includes both drivers' replacement/first binding and restart
flows, old printed-code leakage, same-value/different-version async writes, mixed
wear rejection, source-index migration, native precision, immutable SQL constraints,
exact-epoch Room reconciliation, default QR absence, export referential integrity
and unchanged legacy values. These remain offline validations until tested with
the user's phone, two live sensors and Watch8.
