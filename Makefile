# 流程: make sv -> make sim -> make difftest
#   make rebuild   重新生成 SV + 清掉 Verilator 产物 + 重新编译
#   make difftest  运行 difftest (带 Spike 比对), 日志写到 build/dut_new.{log,err}
#   make all-test  rebuild + difftest
#   make run       不带 Spike 的纯运行(见下方说明)
# Mill 只负责生成 SV；Verilator 外壳源码在 diff-test/；所有产物都在 build/。
TOP      := MyCoreTop
BUILD    := build
SV       := $(BUILD)/filelist.f
SIM      := $(BUILD)/obj/V$(TOP)
BIN      ?= cpu_test/dhrystone.bin
ELF      ?= cpu_test/dhrystone.elf
CYCLES   ?= 1000000
LOG      ?= $(BUILD)/dut_new.log
ERR      ?= $(BUILD)/dut_new.err

# Spike 相关配置
SPIKE_INC := $(HOME)/riscv/spike/include
SPIKE_LIB := $(HOME)/riscv/spike/lib
SPIKE_SMOKE := $(BUILD)/spike_smoke

.PHONY: sv sim run rebuild difftest all-test spike-smoke clean

sv:
	./mill MyCPU.runMain MyCPU.Elaborate $(BUILD)

# 断言和 printf 在 Chisel 7 的 verification 层里, 需要显式 bind 才会被实例化;
# 只 include 普通层的话, assert 模块虽然被编译, 但从不生效。
$(SIM): $(SV) $(wildcard diff-test/*.cpp diff-test/*.h)
	@printf '%s\n' \
	  '`include "verification/layers-MyCoreTop-Verification.sv"' \
	  '`include "verification/assert/layers-MyCoreTop-Verification-Assert.sv"' \
	  > $(BUILD)/verification_bind.sv
	verilator --cc --exe --build --assert -j 0 -Wno-fatal --top-module $(TOP) \
	  --trace-fst --trace-structs \
	  -Mdir $(BUILD)/obj \
	  -CFLAGS "-std=c++17 -O1 -Idiff-test -I$(SPIKE_INC)" \
	  -LDFLAGS "-L$(SPIKE_LIB) -lriscv -lsoftfloat -ldisasm -lfesvr -Wl,-rpath,$(SPIKE_LIB)" \
	  -I$(BUILD)/verification -I$(BUILD)/verification/assert \
	  -y $(BUILD) -f $(SV) $(BUILD)/verification_bind.sv \
	  diff-test/main.cpp diff-test/spike_adapter.cpp

sim: $(SIM)

# 完整重建: 重新生成 SV, 清掉旧的 Verilator 产物, 重新编译
rebuild:
	$(MAKE) sv
	rm -rf $(BUILD)/obj
	$(MAKE) sim

# 运行 difftest: stdout/stderr 分开保存, 结果摘要打印到终端。
# 前缀 - 让仿真失败(返回码非 0)时 make 继续往下打印摘要。
difftest: $(SIM)
	-$(SIM) $(ELF) $(BIN) $(CYCLES) > $(LOG) 2> $(ERR)
	@grep -E '^\[sim\]|^\[diff\]|Assertion' -A2 $(ERR) | head -20
	@grep -E 'Assertion failed' $(LOG) | head -5

# 一条命令: 重建 + 运行
all-test: rebuild difftest

# 原始的单参数运行方式。当前 main.cpp 需要 <elf> <bin> 两个参数,
# 所以这个目标与 main.cpp 的用法不一致, 保留它只是不改变原有目标; 日常请用 difftest。
run: $(SIM)
	$(SIM) $(BIN) $(CYCLES)

# Spike 适配器独立冒烟测试
$(SPIKE_SMOKE): diff-test/spike_smoke.cpp diff-test/spike_adapter.cpp diff-test/spike_adapter.h
	g++ -std=c++20 -O1 -Idiff-test -I$(SPIKE_INC) -L$(SPIKE_LIB) \
	  -o $(SPIKE_SMOKE) diff-test/spike_smoke.cpp diff-test/spike_adapter.cpp \
	  -lriscv -lsoftfloat -ldisasm -lfesvr -Wl,-rpath,$(SPIKE_LIB)

spike-smoke: $(SPIKE_SMOKE)

clean:
	rm -rf $(BUILD)
