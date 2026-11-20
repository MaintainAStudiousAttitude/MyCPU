#include "spike_adapter.h"

#include <riscv/sim.h>
#include <riscv/processor.h>
#include <riscv/mmu.h>
#include <riscv/cfg.h>
#include <fesvr/memif.h>
#include <fesvr/elfloader.h>

#include <cstdio>
#include <cstdlib>
#include <memory>
#include <vector>

SpikeAdapter::SpikeAdapter(const std::string& bin_path,
                           const char* isa,
                           uint64_t mem_base,
                           uint64_t mem_size)
  : sim(nullptr), last_pc(0), last_insn(0)
{
  // 构造内存区域
  std::vector<std::pair<reg_t, abstract_mem_t*>> mems;
  mems.push_back(std::make_pair(mem_base, new mem_t(mem_size)));

  // 构造配置
  cfg_t* cfg = new cfg_t();
  cfg->isa = isa;
  cfg->priv = DEFAULT_PRIV;
  cfg->endianness = endianness_little;

  // 设置 start_pc 为 mem_base
  cfg->start_pc.set_global(mem_base);

  // 构造 HTIF 参数（bin 路径）
  std::vector<std::string> htif_args = {bin_path};

  // 提交日志落点: 默认丢弃, 设置 SPIKE_LOG=<路径> 时写到该文件
  const char* env_log = std::getenv("SPIKE_LOG");
  const char* log_path = (env_log && *env_log) ? env_log : "/dev/null";

  // 构造 sim_t
  sim_t* s = new sim_t(
    cfg,
    false,  // halted
    mems,
    {},     // plugin_device_factories
    false,  // dtb_discovery
    htif_args,
    debug_module_config_t(),  // dm_config
    log_path, // log_path (nullptr 会落到 stderr, 污染 DUT 日志)
    false,    // dtb_enabled
    nullptr,  // dtb_file
    false,    // socket_enabled
    nullptr,  // cmd_file
    std::nullopt  // instruction_limit
  );

  // 手动加载 ELF（load_program 是 protected，直接用 elfloader）
  memif_t memif(s);  // sim_t 继承 chunked_memif_t
  reg_t entry = 0;
  load_elf(bin_path.c_str(), &memif, &entry, 0);

  // 设置 PC 到 entry point
  processor_t* proc = s->get_core(0);
  proc->get_state()->pc = entry;

  // 必须开 commit log, 否则 log_reg_write 不会被填充(Spike 走 fast 路径)。
  // 日志文本本身按上面的 log_path 丢弃或落盘。
  proc->enable_log_commits();

  sim = s;
}

SpikeAdapter::~SpikeAdapter() {
  if (sim) {
    delete static_cast<sim_t*>(sim);
  }
}

bool SpikeAdapter::step() {
  sim_t* s = static_cast<sim_t*>(sim);
  processor_t* proc = s->get_core(0);

  // 清空上一条的 log
  auto state = proc->get_state();
  state->log_reg_write.clear();
  state->log_mem_read.clear();
  state->log_mem_write.clear();

  // 记录步进前的 PC 和指令
  last_pc = state->pc;
  try {
    last_insn = proc->get_mmu()->load<uint32_t>(last_pc);
  } catch (...) {
    last_insn = 0;
  }

  // 用 processor_t::step(1) 单步
  proc->step(1);

  // 提取整数寄存器写回。
  // log_reg_write 的键是 (寄存器号 << 4) | 类型码, 类型码 0 为整数寄存器。
  // (按 Spike 头文件 rocc.h 的 `rd << 4` 写法推断, 需用日志核对)
  // x0 的写入 Spike 也可能记录, 这里跳过, 与 DUT 侧 rd != 0 的判断一致。
  reg_write_ = RegWrite{};
  for (const auto& kv : state->log_reg_write) {
    const uint64_t key = kv.first;
    const int rd = static_cast<int>(key >> 4);
    if ((key & 0xf) != 0 || rd == 0) continue;
    reg_write_.valid = true;
    reg_write_.rd = rd;
    reg_write_.data = kv.second.v[0];
    break;
  }

  // 提取内存写。一条 RV64I store 只产生一条记录, 取第一项。
  // 元组是 (addr, value, size), size 单位为字节; 原生 Spike 日志里 store 的数据
  // 显示为未移位的原始值(如 `mem 0x80001000 0x00000001`), 这里按这个约定处理。
  mem_write_ = MemWrite{};
  if (!state->log_mem_write.empty()) {
    const auto& w = state->log_mem_write[0];
    mem_write_.valid = true;
    mem_write_.addr = std::get<0>(w);
    mem_write_.data = std::get<1>(w);
    mem_write_.size = std::get<2>(w);
  }

  // 检查是否执行到 tohost
  return !s->done();
}

uint64_t SpikeAdapter::get_pc() const {
  sim_t* s = static_cast<sim_t*>(sim);
  return s->get_core(0)->get_state()->pc;
}

uint64_t SpikeAdapter::get_xreg(int idx) const {
  if (idx < 0 || idx > 31) {
    return 0;
  }
  sim_t* s = static_cast<sim_t*>(sim);
  return s->get_core(0)->get_state()->XPR[idx];
}

uint32_t SpikeAdapter::read_mem_word(uint64_t addr) const {
  sim_t* s = static_cast<sim_t*>(sim);
  processor_t* proc = s->get_core(0);
  uint32_t val = 0;
  try {
    // 用 MMU 读取 4 字节
    for (int i = 0; i < 4; i++) {
      uint8_t byte = proc->get_mmu()->load<uint8_t>(addr + i);
      val |= (byte << (i * 8));
    }
  } catch (...) {
    return 0xdeadbeef;
  }
  return val;
}
