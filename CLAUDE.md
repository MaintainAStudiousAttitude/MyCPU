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

- Other specs (all ChiselSim, run with `./mill MyCPU.test.testOnly MyCPU.<Name>`): `TileLinkSpec` (Manager+Slave loopback, 6 cases), `ClintSpec` (5), `RouterSpec` (3), `RouterBackpressureSpec` (random req.valid and resp.ready through Manager -> Router -> memory / CLINT mtimecmp / unmapped, 6 profiles of 200 ops; checks every response against a software model by tag, answered exactly once, and that a D response stays valid with the same tag and data until accepted; 1 case; the Router D channel merge is a locked selection, not RRArbiter, because RRArbiter swapped the output under backpressure), `ExcRollbackSpec` (illegal/ebreak x nops 0..15, checks x5 after rollback; results in `sim-out/exc-result.txt`; env `EXC_CASES`, `EXC_MAX_CYCLES`), `ExcLeakSpec` (the same exception repeated `LEAK_ITERS`=100 times, checks x10..x14 and implicitly the free list; about 20 minutes, run it in the background; results in `sim-out/exc-leak-result.txt`). `IrqSpec` (core interrupt path: one timer and one software interrupt at 16 timings each in a busy loop; checks mcause, that mepc lies inside the program, that exactly one interrupt was taken and the mret return; results in `sim-out/irq-result.txt`; env `IRQ_MAX_CYCLES`, `IRQ_ONLY` such as `soft:4`; tohost 3 = two interrupts taken, 5 = handler check failed; 32/32). `IrqExactSpec` (exact resume: a timer interrupt lands in a store-heavy straight sequence or a loop with a taken branch at 24 timings each; after mret the main code requires x21 == 1, x20 == 24 (no instruction lost or repeated, so mepc is exact) and memory slot k == k + 1 (no store lost or doubled); results in `sim-out/irqx-result.txt`; env `IRQX_MAX_CYCLES`, `IRQX_ONLY` such as `loop:10`; tohost 3 = more than one interrupt, 5 = handler check failed, 7 = x20 wrong, 9 = memory slot wrong; 48/48). `IrqBurstSpec` (back-to-back interrupts: the handler re-arms mtimecmp = mtime + (20 + 3n) and 4 timer interrupts land in the 24 x {addi; sd} sequence; requires x21 == 4, x20 == 24 and memory slot k == k + 1; results in `sim-out/irqb-result.txt`; env `IRQB_MAX_CYCLES`, `IRQB_ONLY` such as `5`; tohost 3 = wrong interrupt count, 5 = handler check failed, 7 = x20 wrong, 9 = memory slot wrong; 16/16). `IrqPrioSpec` (msip and an expired mtimecmp pending together before MIE is enabled, 8 timings; handler records mcause, expects MSI then MTI, x22 == 0x307; results in `sim-out/irqp-result.txt`; env `IRQP_MAX_CYCLES`; 8/8). `CsrRegSpec` (mip ignores writes, mie keeps only bits 3 and 7, mstatus MIE/MPIE read back; results in `sim-out/csrr-result.txt`; env `CSRR_MAX_CYCLES`; 1/1). `IrqMispSpec` (timer interrupt swept over 40 timings in a 24-iteration loop with a branch taken every other iteration; requires x21 == 1, x20 == 24, x25 == 12; results in `sim-out/irqm-result.txt`; env `IRQM_MAX_CYCLES`, `IRQM_ONLY`; 40/40). ExcLeakSpec was rerun after the ROB rollback fixes: 16/16 at IMEM_STALL 0 and 8. Env `IMEM_STALL` (0..15, default 0) makes the SimSoc imem A-channel ready and D-channel valid randomly low with probability about IMEM_STALL/16 (dmem is not stalled); the baselines hold at IMEM_STALL 4, 8, 12 for ExcRollbackSpec and rv64ui-p (8 also for the interrupt specs). Baselines: rv64ui-p 47/53, rv64mi 11/17. Always pass `ISA_RESULT` as an absolute path, otherwise the file lands in the mill sandbox.

- The old chiseltest-based tests (`SystemTop`, `SystemUnitTest`, `BenchmarkSpec`) were deleted. The only active spec is `src/test/scala/MyCPU/isa/IsaSpec.scala`, built on Chisel 7 ChiselSim (Verilator). The `*.scala_disable` files under `src/test/scala/MyCPU/BE/` are not compiled.
- `IsaSpec` runs riscv-tests in a single simulation: per test it soft-resets the core, back-door loads the program, and runs until `tohost` is written or a timeout. Pass is `tohost == 1`; otherwise `TESTNUM = tohost >> 1`, to be matched against the test's `.dump`. Env vars: `ISA_TESTS` (comma-separated, prefix optional), `ISA_PREFIX` (default `rv64ui-p-`), `ISA_DIR`, `ISA_MAX_CYCLES` (default 20000), `ISA_RESULT`. `rv64ui-p-ma_data` is skipped on purpose.
- Read results from `sim-out/isa-result.txt` (one `PASS/FAIL name cycles=N` line per test, appended as each test finishes, cleared at the start of a run), not from terminal output: the per-cycle `printf` probes in the core flood the terminal and Verilator's buffering reorders them against Scala's `println`. The "SUCCESS" line from mill is a task progress line, not a test result. The pass/fail baseline and the list of known failures are kept in `docs/m-mode-progress-notes.org`; compare against `isa-result.txt` after every change.
- `.github/workflows/test.yml` still runs `sbt test` and a `sed` on `build.mill`; it is stale relative to the Mill-only setup.
- Benchmark programs: `cpu_test/` (`crt0.S`, `link.ld`, `main.c`). `cpu_test/hexbash.sh` compiles with `-march=rv64i -mabi=lp64` and converts the binary to a hex file of one little-endian 64-bit word per line. No active spec runs them now.
- Two separate verification paths exist. `IsaSpec` checks `tohost`. The Spike online difftest is a standalone Verilator C++ harness in `diff-test/` (`main.cpp`, `spike_adapter.*`, `commit_event.h`, `mem_model.h`) driven by the root `Makefile` (`make sv`, `make sim`, `make difftest`, `make rebuild`, `make all-test`). It reads `debug_commit`/`debug_store` directly (no DPI-C), steps Spike per commit, and compares PC, instruction, register write and store data; assertions bound from the Chisel verification layer stop it with rc=7. Caveats: Spike is configured as `RV64I` (no Zicsr/M-mode), so CSR/trap programs cannot be diffed yet, and the last run predates the CSR work. The `make run` (argument mismatch) and `make spike-smoke` (missing `spike_smoke.cpp`) targets are broken. Details: `docs/difftest-cpu-debug-notes.org`; `docs/spike-difftest-integration.md` is outdated. `scripts/` also holds an older offline commit-log diff against Spike (`run_difftest.sh`, `gen_spike_log.sh`, `normalize_*.py`, `difftest.py`).

## Architecture

Packages: `MyCPU` (top, tests), `MyCPU.fe`, `MyCPU.be`, `MyCPU.common` (note the source dir is `Common/` but the package is lowercase). Almost everything takes an implicit `CoreParams` (`Common/conifg.scala`; note the filename typo). Shared bundles are in `Common/bundles.scala`, micro-ops in `Common/micro-op.scala`.

`MyCoreTop` = `FrontEnd` + `BackEndTOP`, with two memory ports and a `commit_count` probe. `imem` is a `TileLinkC` (Stage 2, needs an implicit `TileLinkParams`; the TileLink code is in `Common/TileLink*.scala`, plus `Common/CLINT.scala` and `Common/TileLinkRouter.scala`). `dmem` is also a `TileLinkC` at the top level, but the LSU itself still speaks `SimpleMemIO` (Decoupled request, Valid response, no out-of-order returns): `MyCoreTop` converts it with the temporary `SimpleMemToTileLink` (`Common/SimpleMemToTileLink.scala`; `TileLinkManager(1)`, so one request in flight; always a full aligned doubleword, so misaligned loads still shift in the LSU). Remove it when the LSU is rebuilt on TileLink (Stage 4). Known limit: the LSU enters its wait state when a load is accepted from the issue queue and does not look at `dmem.req.ready`, so a load that arrives while a store is still unacknowledged could be lost; the adapter only prints `[DMEM-LOAD-STALL]`.

**Front end** (`fe/Frontend.scala`): fetch of an 8-byte aligned doubleword (two 32-bit instructions per `FetchPacket` vector) through a `TileLinkManager` (Get), into an 8-entry `Queue` that is reset on redirect (synchronous reset, so the old head is still visible on the redirect cycle; the back end blocks dispatch that cycle). Requests are tracked in an in-flight table of `inflight` entries (constructor parameter, default 4, power of 2) used as a FIFO: responses are assumed in order and asserted to be. A redirect marks all in-flight entries `kill`, so their responses are consumed but dropped. A `denied` response is only asserted against for now; it is not turned into an exception. `req.valid` no longer depends on `req.ready`: a depth-1 flow `Queue` (`reqq`) sits in front of the `TileLinkManager`, `if1_valid` comes from the front end's own state only (queue room, in-flight count, no redirect), and `if1_fire = reqq.io.enq.fire`. A request already in `reqq` keeps its address and tag when a redirect changes `pc_reg`; `reqq` is not reset on redirect, so that request still goes out, but its in-flight table entry is killed and the response is dropped. The path where a request is held back (a.ready low) while a redirect arrives is exercised by the imem random stall (`IMEM_STALL`): a temporary probe counted 379/260 (quick group / rv64ui-p) hits at stall 4, 572/434 at 8 and 1099/1320 at 12, and all regressions stayed at baseline (the probe was removed afterwards; this shows the path was hit and passed, not that every timing is correct). A 64-entry direct-mapped BTB (indexed by PC bits above the 8-byte offset, with a slot bit saying which of the two instructions is the branch) predicts taken branches; there is no direction predictor, a BTB hit means predicted taken. The BTB is trained only from `bpu_update`, which comes from the ROB at commit time (`BackEndTOP.io.bpu_update`), not at execute. Unaligned targets are handled with `FetchPacket.valid` (slot 0 invalid when PC bit 2 is set).

**Back end** (`be/be-pipeline.scala` wires everything): Decode -> Rename -> dispatch -> IssueQueue -> RegRead -> PRF -> ALU / LSU -> CDB.
- Dispatch allocates in the ROB and the issue queue in the same cycle; both must be ready (`rob.enq.ready && issue.enq.ready`). The ROB assigns `rob_idx`, which is attached to the uop.
- Two CDBs: `cdb(0)` from ALU (also resolves branches), `cdb(1)` from LSU. They fan out to issue queue wakeup, RegRead bypass, ROB, rename (ready bits) and PRF writeback.
- Issue queue (`issue/issue.scala`) is a non-collapsing slot array with separate priority encoders for the ALU/BRU port and the LSU port (one issue per port per cycle). Uops carry no operand data; RegRead reads the PRF after issue.
- The ROB (`rob/rob.scala`) commits up to 2 per cycle in order. It also holds branch info for the BTB update, PC/inst for debug, and the `rob_result` per entry.

**Misprediction/flush mechanism** (spans ALU, ROB, IssueQueue, LSU, Rename, Frontend):
1. ALU raises `br_res` (mispredicted + `rob_idx`) and `br_redirect`; the frontend redirect fires immediately from execute, not commit.
2. Issue queue and LSU kill wrong-path entries by relative age: `(rob_idx - rob_head_idx)` wraparound compare against the mispredicted branch (`is_Younger`).
3. ROB enters `s_walk`, walking from tail back to the branch, and returns each entry's `p_rd` / `stale_p_rd` through the `rbk_*` signals so Rename restores the RAT and free list. Dispatch is blocked while walking. If a second, older mispredict arrives mid-walk, the target is moved back.
4. Exceptions at commit (illegal instruction, ebreak, fetch misaligned) are detected at the ROB head (`exc_at_head`): the ROB enters `s_walk` (target = head, so the faulting entry is kept), sets `exc_redirect` for one cycle with `exc_redirect_pc = mtvec`, and `ExcInfo` writes mepc/mcause/mtval in the CSR file. Priority: Frontend (cause 0) > Decode (cause 2) > ROB (cause 3). Not implemented: LSU misaligned/access-fault exceptions (Stage 4) and instruction access fault. `rob.enq.ready` is also blocked in the `exc_at_head` trigger cycle (like `irq_at_head`): otherwise a packet allocated in that cycle falls outside the walk range, the walk finishes with `tail := target_ptr + 1`, and head runs past tail (found with `IMEM_STALL=8`, ExcRollbackSpec nops=1). The walk advance/finish block sits before the `br_res` block so a mispredict arriving in the last walk cycle wins by last-connect instead of being lost, and `rbk_valid` requires `rob_busy(walk_idx)` so a re-walk after a restarted rollback does not return the same registers twice. CSR/ecall/mret use a separate commit-time flush path (see below).

**M-mode / CSR** (`be/csr.scala`, ROB, decode): CSR instructions, ecall and mret execute serially at the ROB head and then flush and refetch (`csr_fire`, redirect to `mtvec` / `mepc` / `pc+4`). The ROB reads the CSR address and funct3 from `debug_rob_inst`, whose name is misleading (it is functional now). Design and status: `docs/m-mode-progress-notes.org`.

**Interrupts** (`be/csr.scala`, ROB): `CsrFile` has a real `mie` (MSIE bit 3, MTIE bit 7) and a read-only `mip` that mirrors the CLINT levels (MSIP bit 3, MTIP bit 7), and outputs `irq_pending = mstatus.MIE && ((soft_irq && MSIE) || (timer_irq && MTIE))` with `irq_cause` (top bit set; MSI = 3 has priority over MTI = 7). The ROB takes the interrupt at commit (`irq_at_head`): the head must be complete, without exception, not a CSR instruction, not walking, not in the `exc_redirect` cycle, and `rob_inst_valid(head)` must be true (an invalid slot only carries the packet's base PC, so using it as mepc would re-execute an instruction that already committed; this caused a double interrupt, see the progress notes). The head is not committed: `target_ptr := head - 1` so the head is rolled back too, `exc_redirect` goes to `mtvec`, `irq_redirect` suppresses the commit in the `exc_redirect` cycle, and `enq.ready` is blocked in the trigger cycle. mtvec is direct mode only; wfi is not implemented. While the interrupt rollback runs (`irq_redirect` set), `br_res` mispredicts are ignored: with `target_ptr = head - 1` the age compare in `is_older` (`target_ptr - head`) wraps to the maximum, so a later mispredicted branch would be treated as older and would move the rollback target, leaving instructions between the head and that branch un-rolled-back but still committed while mepc points at the head (found by IrqExactSpec loop n=10). In the trigger cycle itself the `irq_at_head` block comes after the `br_res` block, so its assignments win (read from the code, not covered by a dedicated test). Covered by tests: a store at the ROB head, an exact mepc, an interrupt together with a branch misprediction. Back-to-back interrupts are covered by IrqBurstSpec. MSI-over-MTI priority is covered by IrqPrioSpec, the interrupt CSR bits by CsrRegSpec, and interrupts among frequent mispredicts by IrqMispSpec. Not directly covered: a mispredict arriving in the exact trigger cycle (IrqMispSpec sweeps timings but does not prove that case was hit; the irq_at_head block winning over br_res is only read from the code). The same-cycle dispatch window for synchronous exceptions is closed (see above).

**LSU** (`excuUnit/lsu.scala`): stores go into a speculative store array indexed by `rob_idx` (no conflicts), move to a committed store queue when the ROB signals `commit_store`, and only then write memory. A load issues only when both the committed queue and the speculative array are empty, with one load in flight; there is no forwarding or disambiguation. Suspected bug (from reading the code, not yet confirmed by logs): this only considers stores that have already executed, and the issue queue picks LSU uops by slot index (`PriorityEncoder`), not age, so a younger load may read memory before an older store executes, and an older load may deadlock against a younger executed store. Take this into account for any LSU or issue-queue work.

**Simulation harness** (`src/test/scala/MyCPU/BE/testHarness.scala`): `SimSoc` wraps `MyCoreTop` with a 1 MB `Mem` at 0x80000000 (reset PC 0x80000000), 1-cycle read latency via `RegNext`. Both `imem` and `dmem` of the core are `TileLinkC`. `imem` connects straight to a `TileLinkSlave`; `dmem` goes through a `TileLinkRouter` to a `CLINT` (0x02000000, 64 KB) and a second `TileLinkSlave` (memory at 0x80000000, 1 MB), and an unmapped address gets a `denied` response. Both slaves' backing stores read and write the same `sim_mem`; the byte mask comes from the TileLink request, and both A channels are gated by `!halt_reg`. The CLINT's `timer_irq` and `soft_irq` are wired to `core.io.timer_irq` / `core.io.soft_irq`. The `SimpleMemToTileLink` adapter only warns with `[DMEM-DENIED]` on a denied response instead of asserting, because the known LSU ordering bug (B-class failures) can send a garbage pointer such as 0xdeadbeefdeadbeef to dmem (seen in `ld_st`); restore the assert after the LSU rebuild. The harness terminates when a store hits the `tohost` address (an input, read from the ELF symbol table by the test): compared per 8-byte word, and only the write at in-word offset 0 counts, so the following write to `tohost+4` does not trigger. Value 1 means pass. It has a back-door memory load port and exposes `mcycle` and `minstret` for IPC. `TestHarness` wraps `SimSoc` with `withReset(reset || soft_reset)` so the core can be reset between tests while memory contents are kept.

**Debug/difftest hooks**: `rob.io.debug_commit` (per slot valid/pc/inst/l_rd/p_rd/rf_wen/wdata; `wdata` comes from `rob_result`, or the CSR old value on a CSR commit, and is what the difftest compares) and `debug_store` (from the LSU). `debug_commit_data` (read from the PRF by `p_rd`, which can be overwritten before it is read) still exists but is unused by the difftest. ecall/mret appear in `debug_commit` as ordinary commits with `rf_wen = false`, which does not match Spike's trap semantics.

## docs/

Plans and progress notes (Chinese and English). The authoritative progress reference is `m-mode-progress-notes.org` (append-only, newest at the bottom; sections tagged 【历史】 are superseded design discussion).

### M-mode / Stage 1 documentation

- `m-mode-scope.org`: scope of the M-mode work (target tests, CSR list), with a status table at the top.
- `m-mode-progress-notes.org`: design, implementation record, test infrastructure, rv64ui-p results and next steps.
- `difftest-cpu-debug-notes.org`: Spike difftest structure and the bugs found with it.
- `spike-difftest-integration.md`: early difftest notes (2026-11-08), outdated, kept as history.
- `sv_verify_plan.org`: SV assertion/coverage verification design; mostly not implemented.

### TileLink / Stage 2 documentation

Located in `docs/tilelink/` (6 core documents, ~6100 lines):

1. **01-tilelink-spec.org**: TL-C complete specification + TL-UH implementation matrix + parameterization design
   - TL-C interface definition (Channel A/D/E, all opcodes)
   - Stage 2 implementation scope (Get, PutFullData, PutPartial, Arithmetic, Logical)
   - Stage 6 reserved operations (Intent, AcquireBlock, AcquirePerm)
   - Parameter design: dataBits (64 → 128), idBits (4)

2. **02-tilelink-implementation.org**: TL-UH detailed implementation + state machines + Chisel framework
   - Operation details (Get, Put*, Arithmetic, Logical)
   - Manager/Slave state machines
   - Out-of-order response handling
   - Chisel Bundle definitions and helper functions

3. **03-core-adaptation.org**: Frontend + LSU TileLink adaptation design
   - SimpleMemIO → TileLink conversion
   - Frontend: instruction fetch adaptation
   - LSU: Load/Store/AMO adaptation + out-of-order response table
   - source ID management

4. **04-tilelink-axi4-bridge.org**: TileLink → AXI4 bridge design
   - Protocol comparison (TileLink vs AXI4)
   - TL-UH → AXI4 bridge (Stage 2)
   - TL-C → AXI-ACE bridge upgrade (Stage 6)
   - Out-of-order handling and ID mapping

5. **05-clint-integration.org**: CLINT + TestHarness redesign
   - CLINT register definition (msip, mtimecmp, mtime)
   - Interrupt logic (timer + software interrupts)
   - TestHarness: TileLinkMemory implementation
   - Address decode and system integration

6. **README.org**: Documentation index + design decisions + progress tracking

**Design decision**: TL-C interface + TL-UH implementation (no converter layer)
- Stage 2: Implement 5 operations (Get, PutFullData, PutPartial, Arithmetic, Logical)
- Stage 6: Extend to full TL-C (add Intent, AcquireBlock, AcquirePerm)
- Interface remains unchanged across stages
- Total cost: 20-25 days (Stage 2: 12-18 days, Stage 6: 10-15 days incremental)

## Workflow conventions

- Every code modification must wait for human review before proceeding. This is the default unless explicitly told otherwise to enter an automated flow.
- Only create new design/specification documents in `docs/` when initiating a new development phase or module; avoid generating post-task summaries, walkthroughs, or ad-hoc notes (output those in chat or append to existing `docs/` files instead).

## Known inconsistencies

- README.md says there is no branch predictor and IPC is about 0.428; the code now has the BTB (commit "BPU finish"), so that baseline is outdated.
- README says the PRF is LUTRAM-based and LSU scheduling is conservative; the latter is still accurate.
