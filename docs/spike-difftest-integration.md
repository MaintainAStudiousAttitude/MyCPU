> **【2026-11-19 标注:本文已过时,仅作历史记录】** 本文写于 2026-11-08~10,下面几点已被后续工作取代,以
> `difftest-cpu-debug-notes.org`(文首"状态更新"一节)和 `diff-test/main.cpp` 为准:
> - "只比对了 PC 和指令"(问题 2):**已改**。寄存器写值和 store 现已与 Spike 比对,`enable_log_commits()` 已启用。
> - "比对逻辑不匹配双发射顺序"(问题 1):**不成立**。ROB 按序提交,槽 0 一定比槽 1 老,槽序就是程序序。
> - "order 61 缺少 bnez 的提交"和前端丢包假设:**已确认并修复**(`if1_ready` 现在计入飞行中的包),另修了 ROB bubble 死锁和 BTB 包内起点误命中,最近一次运行 `rc=0`、118 条提交。
> - "异常重定向到 PC=0"仍未修复;"MemModel 与 Spike 各自维护内存"仍成立。
> - Spike 的 ISA 仍是 `RV64I`,且最近一次 difftest 运行(11-17)早于 CSR/ecall/mret 的 RTL 改动,此后未重编重跑。
> - 迁移计划文档(`20261105T200500--mycpu-chisel-migration-and-difftest-plan__mycpu_plan.org`)已被移出 `docs/`,本文不再引用它。

# Spike Diff-Testing 集成进度笔记

**日期**: 2026-11-08  
**状态**: 基础框架完成，首次运行成功，发现比对逻辑问题

## 本次完成内容

### 1. Spike 适配器实现
创建了 `diff-test/spike_adapter.{h,cpp}`，封装 Spike ISA 模拟器用于 diff-testing：

**关键功能**:
- 构造时加载 ELF 到 Spike 内存（RV64I, 128MB @ 0x80000000）
- `step()`: 单步执行一条指令，返回是否到达 tohost
- `get_last_pc()` / `get_last_insn()`: 获取刚执行的 PC 和指令机器码
- `get_xreg(idx)`: 读取整数寄存器 x0-x31
- `read_mem_word(addr)`: 调试用内存读取

**实现细节**:
- 使用 `fesvr::load_elf` 加载 ELF（绕过 HTIF 的 protected `load_program()`）
- 每次 `step()` 前记录 PC 并从 MMU 取指令字，供比对使用
- 通过 `processor_t::step(1)` 单步执行

### 2. Verilator 集成
修改 `diff-test/main.cpp`，在 DUT 提交时同步推进 Spike：

**改动**:
- 增加 `#include "spike_adapter.h"`
- 构造 `SpikeAdapter` 实例，传入 ELF 路径
- 在每个 commit slot（0 和 1）的宏里调用 `spike.step()` 并比对：
  - PC 不匹配 → 报错 rc=5
  - 指令不匹配 → 报错 rc=5
  - Spike 到达 tohost 但 DUT 还在跑 → 报错 rc=4

**命令行参数**: 改为 `<program.elf> <program.bin>`（ELF 给 Spike，BIN 给 DUT 的 MemModel）

### 3. 构建系统更新
修改 `Makefile`：
- 添加 `-I$(SPIKE_INC)` 到 `-CFLAGS`
- 添加 `-L$(SPIKE_LIB) -lriscv -lsoftfloat -ldisasm -lfesvr -Wl,-rpath,$(SPIKE_LIB)` 到 `-LDFLAGS`
- 在源文件列表增加 `diff-test/spike_adapter.cpp`

**依赖**:
```makefile
SPIKE_ROOT ?= $(HOME)/riscv/spike
SPIKE_INC  := $(SPIKE_ROOT)/include
SPIKE_LIB  := $(SPIKE_ROOT)/lib
```

### 4. 首次运行结果
```bash
build/obj/VMyCoreTop cpu_test/dhrystone.elf cpu_test/dhrystone.bin 10000
```

**结果**:
- ✅ 成功提交前 61 条指令，PC 和指令完全匹配
- ❌ 在 order=61 处检测到 mismatch：
  ```
  DUT: pc=0x80000030 inst=0x00078613  (循环头)
  REF: pc=0x80000040 inst=0xfe0718e3  (分支指令)
  ```
- 最终状态：cycle=104, commits=62, rc=5 (mismatch)

## 发现的问题

### 问题 1: 比对逻辑不匹配双发射顺序
**现象**: DUT 是双发射乱序核，一拍可能提交 slot 0 和 slot 1 两条指令。当前实现在每个 slot 提交时立即调用 `spike.step()` 一次，导致：
- 如果 DUT 先提交 slot 0（PC=A），再提交 slot 1（PC=B）
- Spike 在比对 slot 0 时步进到 PC=A，比对 slot 1 时步进到 PC=B
- 但如果 DUT 因为分支预测或调度原因，两个 slot 的提交顺序与程序序不同，就会 mismatch

**根本原因**: 当前按**槽序**（slot 0 → slot 1）逐一比对，但应该按**程序序**（PC 顺序）比对。

### 问题 2: 只比对了 PC 和指令
当前未比对：
- 寄存器写值（`rd_wdata` vs Spike 的 `state->log_reg_write`）
- 内存写（store 指令的地址、掩码、数据）

### 问题 3: 未处理异常和分支预测差异
- DUT 有 BTB 分支预测，Spike 没有
- 虽然最终正确路径一致，但提交时机可能不同
- 异常和中断处理未验证

## 下一步工作

### 优先级 1: 修正比对逻辑
1. **收集一拍内的全部提交**：
   - 先遍历 slot 0 和 slot 1，收集所有 valid 的提交到一个数组
   - 按 PC 排序（程序序）
   
2. **批量推进 Spike**：
   - 根据 DUT 本拍提交的指令数 N，Spike 连续 `step()` N 次
   - 收集 Spike 的 N 条指令到数组
   
3. **按程序序比对**：
   - 逐条比对 PC、指令、寄存器写（需解析 rd 或从 commit 信号拿）

### 优先级 2: 增强比对内容
1. **寄存器写比对**：
   - DUT 从 `debug_commit_N_{rf_wen, l_rd, wdata}` 拿
   - Spike 从 `state->log_reg_write` 拿（注意：当前代码在 `step()` 前 clear 了，需要改为步进后立即读取）

2. **内存写比对**：
   - DUT 从 `debug_store_N_{valid, addr, size, data}` 拿
   - Spike 从 `state->log_mem_write` 拿

### 优先级 3: 健壮性改进
1. 支持从 ELF 直接加载到 MemModel（避免维护 .bin 和 .elf 两份）
2. 增加详细的 mismatch 诊断（打印双方的寄存器状态）
3. 添加断点功能（在特定 PC 或指令数停下检查）
4. 处理 Spike 的 commit log（目前注释了 `enable_log_commits()`）

## 文件清单

**新增文件**:
- `diff-test/spike_adapter.h` (45 行)
- `diff-test/spike_adapter.cpp` (128 行)

**修改文件**:
- `diff-test/main.cpp`: 集成 Spike 比对逻辑
- `Makefile`: 添加 Spike 链接依赖

**依赖环境**:
- Spike 安装在 `~/riscv/spike/`（include/ 和 lib/）
- 链接库：libriscv, libfesvr, libsoftfloat, libdisasm

## 参考命令

```bash
# 生成 SystemVerilog
./mill MyCPU.runMain MyCPU.Elaborate build

# 构建 Verilator 仿真器（带 Spike）
make sim

# 运行 diff-test
build/obj/VMyCoreTop cpu_test/dhrystone.elf cpu_test/dhrystone.bin 10000

# 返回码
# 0 = pass (tohost==1)
# 1 = timeout
# 3 = tohost!=1
# 4 = Spike 到达 tohost 但 DUT 还在跑
# 5 = PC/指令 mismatch
```

## 已知限制

1. **单核验证**: 当前只验证 core 0，未处理多核
2. **RV64I only**: 未实现 M/A/F/D 扩展的比对
3. **无异常验证**: 未测试异常、中断、CSR 操作
4. **双发射顺序问题**: 见"问题 1"

## 技术债务

1. `spike_adapter.cpp` 第 64 行注释了 `enable_log_commits()`，导致 `log_reg_write` 为空，需要启用并正确读取
2. `main.cpp` 中 MemModel 和 Spike 各自维护内存副本，store 操作只写 MemModel，未同步到 Spike
3. 编译时有 C++20 warnings（Spike 头文件的 bit-field 初始化），可升级到 `-std=c++20` 消除
4. 异常重定向到 PC=0 的问题（CLAUDE.md 已记录）未修复

## 待确认：原生 Spike 与 build/dut.log 的对照（2026-11-10）

对照文件：`build/spike_raw.log`（原生 spike，前 90 行）与 `build/dut.log`（前 90 行）。

**结论 1：Spike 侧可信。** 原生 Spike 先跑 0x1000 处 5 条 boot ROM 指令，之后从 0x80000000 起的序列与适配器一致。循环体每圈 5 条（0x30 mv、0x34 addiw、0x38 addw、0x3c mv、0x40 bnez），order 61 应为 0x40。

**结论 2（已作废）：0x34/0x38 指令错位只存在于旧的 `build/dut.log`。**
- `dut.log` 的时间戳是 11-08 17:26，来自旧版本，首行命令也是改参数前的写法，不能代表当前 RTL。
- 用当前二进制重跑得到 `build/dut_new.log`（11-10 16:40），order 8 是 `0x34 addiw`，order 9 是 `0x38 addw`，与 Spike 一致，没有错位。
- ROB 的 `debug_commit` 里 `pc` 和 `inst` 都来自分配时的同一个 uop（`rob.scala` 的 `rob_pc`、`debug_rob_inst`），没有 pc 与 inst 配对出错的路径。

**结论 3（当前唯一的 mismatch）：order 61 缺少 `0x40 bnez` 的提交。**
- `build/dut_new.err`：`MISMATCH at order 61`，DUT 给出 `pc=0x80000030`，REF 为 `pc=0x80000040`，cycle=104，commits=62。
- 前 10 圈循环的 `bnez` 都正常提交；第 11 圈的 order 57 到 60 是 `0x30`、`0x34`、`0x38`、`0x3c`，随后直接是下一圈的 `0x30`，`bnez` 没有出现。
- 到 order 60 为止写回值都与 Spike 一致，下一圈 `0x30` 的写回值 0x90 也正确。所以只是提交流少一条，没有算错。

**对 `bnez` 的 Chisel 检查（假设，尚未用仿真验证）：**
- `bnez` 位于 0x40，是取指块 `0x40~0x47` 的 slot 0。BTB 预测 taken 时，`Frontend.scala` 把 slot 1 置为无效，这个块里只有 `bnez` 一条有效指令。
- 丢失的是整个取指包。可疑点在 `Frontend.scala` 的取指握手：`if1_fire` 只检查 `fq.io.enq.ready`，但 `fq.io.enq.valid` 要晚一拍（`if2`）才拉高。若 `if1` 检查时队列有 7 项，同拍 `if2` 的包入队后变成满，下一拍 `if2` 的包到达时 `enq.ready=0`，该包会被 `Queue` 直接丢弃，没有重发。
- 这个解释与现象吻合：后端依赖链使队列逐渐积压，约在第 11 圈填满；被丢的包恰好是只含 `bnez` 的 0x40 块；预测 taken 与实际一致，不会触发重定向，所以没有其他副作用。
- 其他路径检查结果：`DecodeLogicCore` 对 `BNE` 的 `LEGAL` 为 Y；`rob.scala` 的 `debug_commit.valid = cmt_fire && rob_inst_valid`，`rob_inst_valid` 来自 uop 的 `valid`，`bnez` 译码有效；没有看到 ROB 或译码主动丢掉它的路径。

**待办：**
1. 验证上述假设：在 `Frontend.scala` 临时加 `assert(!(fq.io.enq.valid && !fq.io.enq.ready))`，或用 printf 打印 `fq.io.enq.valid && !fq.io.enq.ready` 的周期和 `if2_pc_reg`。若在 cycle 100 附近触发且 `if2_pc_reg=0x80000040`，即可确认。
2. 确认后修复：让 `if1_fire` 考虑在途的 `if2` 包（例如要求队列至少留 2 个空位，或给 `if2` 增加一级缓冲并按其 ready 反压）。
3. 修复后重跑 diff-test，再看是否有新的 mismatch。

---

**下次对话重点**: 修复"问题 1"的比对逻辑，实现按程序序比对，并增加寄存器写验证。
