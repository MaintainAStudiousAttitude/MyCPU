// 提交事件：比较器与 Spike 适配器只依赖这个结构，字段命名参照 RVFI。
// 事件来源（现在是 Verilator 顶层端口，以后可换 DPI-C）只负责填充它。
#pragma once
#include <cstdint>

struct CommitEvent {
  uint32_t hart_id = 0;   // 事件源实例序号，单核恒为 0
  uint64_t order   = 0;   // 该 hart 内的提交序号
  uint64_t pc      = 0;
  uint32_t insn    = 0;
  uint8_t  rd_addr = 0;   // 逻辑目的寄存器；rf_wen=0 或 x0 时不比较
  bool     rf_wen  = false;
  uint64_t rd_wdata = 0;

  bool     mem_write = false;  // store
  uint64_t mem_addr  = 0;
  uint8_t  mem_wmask = 0;      // 字节掩码，已按地址低 3 位移位
  uint64_t mem_wdata = 0;      // 已按掩码清零
};
