# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project

"Baby R10k": a RV64I dual-issue out-of-order superscalar core written in Chisel (Scala), targeting FPGA (PYNQ-Z2 / xc7z020). Design is modeled on MIPS R10000 and BOOM (explicit renaming with a unified PRF, no data in the issue queue). README.md is in Chinese and is partly stale (see Known inconsistencies).

## Build and test

Mill is the only build system (`./mill` wrapper, Mill 1.1.2; Chisel 7.16.0, Scala 2.13.18, scalatest 3.2.20). `build.sbt` was deleted. `.mill-jvm-opts` (`-Dchisel.project.root=${PWD}`) must be kept; Chisel needs it.

```
./mill MyCPU.compile                           # compile main sources
./mill MyCPU.test                              # run all tests
./mill MyCPU.test.testOnly MyCPU.IsaSpec       # riscv-tests rv64ui-p-* (see Test state)
./mill MyCPU.runMain MyCPU.Elaborate           # emit SystemVerilog (firtool; output name set in Elaborate.scala)
scripts/build_isa_hex.sh                       # riscv-tests ELF -> sim-out/isa-hex/*.hex + *.tohost (run before IsaSpec)
```

The Mill module is declared as `object \`MyCPU\` extends SbtModule` with `moduleDir = super.moduleDir / os.up`, so sources live in the usual sbt layout `src/main/scala` and `src/test/scala`.

`Elaborate.scala` builds `MyCoreTop` with a hardcoded `CoreParams` (64 PRegs, 16 ROB entries, 8 issue entries). `IsaSpec` uses its own params (16 ROB / 8 issue), so parameter changes in one place do not propagate.

The repo root contains generated artifacts (`*.sv`, `BabyR10k_Core.v`, `filelist.f`, `sv-test/`, `verification/`, `out/`, `.metals/`); do not hand-edit them. Regenerate via Elaborate.

### Test state and caveats

- The old chiseltest-based tests (`SystemTop`, `SystemUnitTest`, `BenchmarkSpec`) were deleted. The only active spec is `src/test/scala/MyCPU/isa/IsaSpec.scala`, built on Chisel 7 ChiselSim (Verilator). The `*.scala_disable` files under `src/test/scala/MyCPU/BE/` are not compiled.
- `IsaSpec` runs riscv-tests in a single simulation: per test it soft-resets the core, back-door loads the program, and runs until `tohost` is written or a timeout. Pass is `tohost == 1`; otherwise `TESTNUM = tohost >> 1`, to be matched against the test's `.dump`. Env vars: `ISA_TESTS` (comma-separated, prefix optional), `ISA_PREFIX` (default `rv64ui-p-`), `ISA_DIR`, `ISA_MAX_CYCLES` (default 20000), `ISA_RESULT`. `rv64ui-p-ma_data` is skipped on purpose.
- Read results from `sim-out/isa-result.txt` (one `PASS/FAIL name cycles=N` line per test, appended as each test finishes, cleared at the start of a run), not from terminal output: the per-cycle `printf` probes in the core flood the terminal and Verilator's buffering reorders them against Scala's `println`. The "SUCCESS" line from mill is a task progress line, not a test result. The pass/fail baseline and the list of known failures are kept in `docs/m-mode-progress-notes.org`; compare against `isa-result.txt` after every change.
- `.github/workflows/test.yml` still runs `sbt test` and a `sed` on `build.mill`; it is stale relative to the Mill-only setup.
- Benchmark programs: `cpu_test/` (`crt0.S`, `link.ld`, `main.c`). `cpu_test/hexbash.sh` compiles with `-march=rv64i -mabi=lp64` and converts the binary to a hex file of one little-endian 64-bit word per line. No active spec runs them now.
- Two separate verification paths exist. `IsaSpec` checks `tohost`. The Spike online difftest is a standalone Verilator C++ harness in `diff-test/` (`main.cpp`, `spike_adapter.*`, `commit_event.h`, `mem_model.h`) driven by the root `Makefile` (`make sv`, `make sim`, `make difftest`, `make rebuild`, `make all-test`). It reads `debug_commit`/`debug_store` directly (no DPI-C), steps Spike per commit, and compares PC, instruction, register write and store data; assertions bound from the Chisel verification layer stop it with rc=7. Caveats: Spike is configured as `RV64I` (no Zicsr/M-mode), so CSR/trap programs cannot be diffed yet, and the last run predates the CSR work. The `make run` (argument mismatch) and `make spike-smoke` (missing `spike_smoke.cpp`) targets are broken. Details: `docs/difftest-cpu-debug-notes.org`; `docs/spike-difftest-integration.md` is outdated. `scripts/` also holds an older offline commit-log diff against Spike (`run_difftest.sh`, `gen_spike_log.sh`, `normalize_*.py`, `difftest.py`).

## Architecture

Packages: `MyCPU` (top, tests), `MyCPU.fe`, `MyCPU.be`, `MyCPU.common` (note the source dir is `Common/` but the package is lowercase). Almost everything takes an implicit `CoreParams` (`Common/conifg.scala`; note the filename typo). Shared bundles are in `Common/bundles.scala`, micro-ops in `Common/micro-op.scala`.

`MyCoreTop` = `FrontEnd` + `BackEndTOP`, with two memory ports (`imem`, `dmem`, both `SimpleMemIO`: Decoupled request, Valid response, no out-of-order returns) and a `commit_count` probe.

**Front end** (`fe/Frontend.scala`): 2-stage fetch of an 8-byte aligned doubleword (two 32-bit instructions per `FetchPacket` vector), into an 8-entry `Queue` that is reset on redirect. A 64-entry direct-mapped BTB (indexed by PC bits above the 8-byte offset, with a slot bit saying which of the two instructions is the branch) predicts taken branches; there is no direction predictor, a BTB hit means predicted taken. The BTB is trained only from `bpu_update`, which comes from the ROB at commit time (`BackEndTOP.io.bpu_update`), not at execute. Unaligned targets are handled with `FetchPacket.valid` (slot 0 invalid when PC bit 2 is set).

**Back end** (`be/be-pipeline.scala` wires everything): Decode -> Rename -> dispatch -> IssueQueue -> RegRead -> PRF -> ALU / LSU -> CDB.
- Dispatch allocates in the ROB and the issue queue in the same cycle; both must be ready (`rob.enq.ready && issue.enq.ready`). The ROB assigns `rob_idx`, which is attached to the uop.
- Two CDBs: `cdb(0)` from ALU (also resolves branches), `cdb(1)` from LSU. They fan out to issue queue wakeup, RegRead bypass, ROB, rename (ready bits) and PRF writeback.
- Issue queue (`issue/issue.scala`) is a non-collapsing slot array with separate priority encoders for the ALU/BRU port and the LSU port (one issue per port per cycle). Uops carry no operand data; RegRead reads the PRF after issue.
- The ROB (`rob/rob.scala`) commits up to 2 per cycle in order. It also holds branch info for the BTB update, PC/inst for debug, and the `rob_result` per entry.

**Misprediction/flush mechanism** (spans ALU, ROB, IssueQueue, LSU, Rename, Frontend):
1. ALU raises `br_res` (mispredicted + `rob_idx`) and `br_redirect`; the frontend redirect fires immediately from execute, not commit.
2. Issue queue and LSU kill wrong-path entries by relative age: `(rob_idx - rob_head_idx)` wraparound compare against the mispredicted branch (`is_Younger`).
3. ROB enters `s_walk`, walking from tail back to the branch, and returns each entry's `p_rd` / `stale_p_rd` through the `rbk_*` signals so Rename restores the RAT and free list. Dispatch is blocked while walking. If a second, older mispredict arrives mid-walk, the target is moved back.
4. `rob.flush_pipeline` (exception at commit) also asserts `redirect_valid`, but `redirect_pc` is hardwired to 0 on that path and the ROB does not advance head or roll back RAT/free list there, so general exceptions do not work yet. CSR/ecall/mret use a separate commit-time flush path (see below).

**M-mode / CSR** (`be/csr.scala`, ROB, decode): CSR instructions, ecall and mret execute serially at the ROB head and then flush and refetch (`csr_fire`, redirect to `mtvec` / `mepc` / `pc+4`). The ROB reads the CSR address and funct3 from `debug_rob_inst`, whose name is misleading (it is functional now). Design and status: `docs/m-mode-progress-notes.org`.

**LSU** (`excuUnit/lsu.scala`): stores go into a speculative store array indexed by `rob_idx` (no conflicts), move to a committed store queue when the ROB signals `commit_store`, and only then write memory. A load issues only when both the committed queue and the speculative array are empty, with one load in flight; there is no forwarding or disambiguation. Suspected bug (from reading the code, not yet confirmed by logs): this only considers stores that have already executed, and the issue queue picks LSU uops by slot index (`PriorityEncoder`), not age, so a younger load may read memory before an older store executes, and an older load may deadlock against a younger executed store. Take this into account for any LSU or issue-queue work.

**Simulation harness** (`src/test/scala/MyCPU/BE/testHarness.scala`): `SimSoc` wraps `MyCoreTop` with a 1 MB `Mem` at 0x80000000 (reset PC 0x80000000), 1-cycle read latency via `RegNext`, and terminates when a store hits the `tohost` address (an input, read from the ELF symbol table by the test); value 1 means pass. It has a back-door memory load port and exposes `mcycle` and `minstret` for IPC. `TestHarness` wraps `SimSoc` with `withReset(reset || soft_reset)` so the core can be reset between tests while memory contents are kept.

**Debug/difftest hooks**: `rob.io.debug_commit` (per slot valid/pc/inst/l_rd/p_rd/rf_wen/wdata; `wdata` comes from `rob_result`, or the CSR old value on a CSR commit, and is what the difftest compares) and `debug_store` (from the LSU). `debug_commit_data` (read from the PRF by `p_rd`, which can be overwritten before it is read) still exists but is unused by the difftest. ecall/mret appear in `debug_commit` as ordinary commits with `rf_wen = false`, which does not match Spike's trap semantics.

## docs/

Plans and progress notes (Chinese). The authoritative progress reference is `m-mode-progress-notes.org` (append-only, newest at the bottom; sections tagged 【历史】 are superseded design discussion).
- `m-mode-scope.org`: scope of the M-mode work (target tests, CSR list), with a status table at the top.
- `m-mode-progress-notes.org`: design, implementation record, test infrastructure, rv64ui-p results and next steps.
- `difftest-cpu-debug-notes.org`: Spike difftest structure and the bugs found with it.
- `spike-difftest-integration.md`: early difftest notes (2026-11-08), outdated, kept as history.
- `sv_verify_plan.org`: SV assertion/coverage verification design; mostly not implemented.

## Workflow conventions

- Every code modification must wait for human review before proceeding. This is the default unless explicitly told otherwise to enter an automated flow.
- Plans and progress summaries/notes belong in the `docs/` folder.

## Known inconsistencies

- README.md says there is no branch predictor and IPC is about 0.428; the code now has the BTB (commit "BPU finish"), so that baseline is outdated.
- README says the PRF is LUTRAM-based and LSU scheduling is conservative; the latter is still accurate.
