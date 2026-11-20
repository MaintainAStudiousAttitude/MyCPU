#ifndef SPIKE_ADAPTER_H
#define SPIKE_ADAPTER_H

#include <cstdint>
#include <string>

// Spike ISA simulator adapter for diff-testing
//
// Spike 的提交日志默认丢弃(写到 /dev/null)。设置环境变量 SPIKE_LOG=<文件路径>
// 可以把它写到文件,方便失配后回看 Spike 的完整提交序列。
class SpikeAdapter {
public:
  // 上一条指令对整数寄存器的写回(x0 不算)
  struct RegWrite {
    bool valid = false;
    int rd = 0;
    uint64_t data = 0;
  };

  // 上一条指令的内存写(store)。size 单位是字节, data 是未移位的原始值(低位对齐)。
  struct MemWrite {
    bool valid = false;
    uint64_t addr = 0;
    uint64_t data = 0;
    uint8_t size = 0;
  };

  // 构造 Spike 实例，加载 ELF 二进制
  // bin_path: ELF 文件路径
  // isa: 指令集字符串（如 "RV64I"）
  // mem_base: 内存起始地址
  // mem_size: 内存大小
  SpikeAdapter(const std::string& bin_path,
               const char* isa = "RV64I",
               uint64_t mem_base = 0x80000000,
               uint64_t mem_size = 128 * 1024 * 1024);

  ~SpikeAdapter();

  // 单步执行一条指令，返回 false 表示执行到 tohost 结束
  bool step();

  // 获取当前 PC
  uint64_t get_pc() const;

  // 获取上一条指令的 PC 和机器码
  uint64_t get_last_pc() const { return last_pc; }
  uint32_t get_last_insn() const { return last_insn; }

  // 获取上一条指令的整数寄存器写回
  RegWrite get_reg_write() const { return reg_write_; }

  // 获取上一条指令的内存写
  MemWrite get_mem_write() const { return mem_write_; }

  // 获取整数寄存器值（x0-x31）
  uint64_t get_xreg(int idx) const;

  // 获取内存字（用于调试）
  uint32_t read_mem_word(uint64_t addr) const;

private:
  void* sim;           // sim_t* (opaque)
  uint64_t last_pc;
  uint32_t last_insn;
  RegWrite reg_write_;
  MemWrite mem_write_;
};

#endif // SPIKE_ADAPTER_H
