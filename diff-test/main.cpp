// Verilator diff-testing harness: DUT + Spike golden model
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include "VMyCoreTop.h"
#include "verilated.h"
#include "verilated_fst_c.h"
#include "commit_event.h"
#include "mem_model.h"
#include "spike_adapter.h"

static const uint64_t TOHOST = 0x80001000ull;

// 线上 size 只有 2 位：MT_D=4 被截成 0，所以 0=D, 1=B, 2=H, 3=W
static uint8_t size_to_mask(unsigned size_code, uint64_t addr) {
  static const uint8_t base[4] = {0xff, 0x01, 0x03, 0x0f};
  return (uint8_t)((base[size_code & 3] << (addr & 7)) & 0xff);
}

static uint64_t byte_mask_to_bits(uint8_t m) {
  uint64_t r = 0;
  for (int i = 0; i < 8; i++)
    if (m & (1u << i)) r |= 0xffull << (8 * i);
  return r;
}

static void print_event(const CommitEvent& e) {
  printf("COMMIT hart=%u order=%llu pc=0x%016llx inst=0x%08x rd=%u wen=%d wdata=0x%016llx",
         e.hart_id, (unsigned long long)e.order, (unsigned long long)e.pc, e.insn,
         e.rd_addr, e.rf_wen, (unsigned long long)e.rd_wdata);
  if (e.mem_write)
    printf(" st_addr=0x%llx st_mask=0x%02x st_data=0x%016llx",
           (unsigned long long)e.mem_addr, e.mem_wmask, (unsigned long long)e.mem_wdata);
  printf("\n");
}

int main(int argc, char** argv) {
  Verilated::commandArgs(argc, argv);
  // 断言用 $fatal: 默认 Verilator 会直接 abort, 来不及打印结果行和关闭波形。
  // 关掉后它只置 gotError/gotFinish, 由下面的主循环检查并以 rc=7 正常收尾。
  Verilated::fatalOnError(false);
  if (argc < 3) {
    fprintf(stderr, "usage: %s <program.elf> <program.bin> [max_cycles]\n", argv[0]);
    fprintf(stderr, "  .elf for Spike, .bin for DUT memory\n");
    return 2;
  }
  uint64_t max_cycles = argc > 3 ? strtoull(argv[3], nullptr, 0) : 1000000;

  // 初始化 Spike 参考模型（用 ELF）
  SpikeAdapter spike(argv[1]);

  MemModel mem;
  // DUT 用 .bin 加载
  if (!mem.load_bin(argv[2])) {
    fprintf(stderr, "cannot load %s\n", argv[2]);
    return 2;
  }

  VMyCoreTop* top = new VMyCoreTop;
  VerilatedFstC* tfp = new VerilatedFstC;
  Verilated::traceEverOn(true);
  top->trace(tfp, 99);
  tfp->open("build/wave.fst");

  uint64_t order = 0, cycle = 0;
  bool imem_rv = false, dmem_rv = false;
  uint64_t imem_rd = 0, dmem_rd = 0;
  int rc = 1;  // 1: 超时

  top->clock = 0;
  top->reset = 1;
  top->io_imem_req_ready = 1;
  top->io_dmem_req_ready = 1;
  top->io_imem_resp_valid = 0;
  top->io_dmem_resp_valid = 0;
  top->eval();

  for (cycle = 0; cycle < max_cycles + 5; cycle++) {
    if (cycle == 5) top->reset = 0;
    top->clock = 0;
    top->eval();
    tfp->dump(cycle * 2);

    bool done = false;
    if (!top->reset) {
      // ---- 上升沿之前采样（此时输出反映本拍将要发生的事）----
      imem_rv = top->io_imem_req_valid;
      imem_rd = mem.read64(top->io_imem_req_bits_addr);

      bool d_fire = top->io_dmem_req_valid;
      bool d_write = d_fire && top->io_dmem_req_bits_cmd == 2;  // MC_W
      dmem_rv = d_fire && !d_write;
      dmem_rd = mem.read64(top->io_dmem_req_bits_addr);
      if (d_write)
        mem.write(top->io_dmem_req_bits_addr, top->io_dmem_req_bits_data,
                  size_to_mask(top->io_dmem_req_bits_size, top->io_dmem_req_bits_addr));

      // ---- 提交事件，按槽序 0、1 ----
#define SLOT(N)                                                                   \
  if (top->io_debug_commit_##N##_valid) {                                         \
    CommitEvent e;                                                                \
    e.order = order++;                                                            \
    e.pc = top->io_debug_commit_##N##_pc;                                         \
    e.insn = top->io_debug_commit_##N##_inst;                                     \
    e.rd_addr = top->io_debug_commit_##N##_l_rd;                                  \
    e.rf_wen = top->io_debug_commit_##N##_rf_wen;                                 \
    e.rd_wdata = top->io_debug_commit_##N##_wdata;                                \
    if (top->io_debug_store_##N##_valid) {                                        \
      e.mem_write = true;                                                         \
      e.mem_addr = top->io_debug_store_##N##_addr;                                \
      e.mem_wmask = size_to_mask(top->io_debug_store_##N##_size, e.mem_addr);     \
      e.mem_wdata = top->io_debug_store_##N##_data & byte_mask_to_bits(e.mem_wmask); \
      if (e.mem_addr == TOHOST) { done = true; rc = (e.mem_wdata == 1) ? 0 : 3; } \
    }                                                                             \
    print_event(e);                                                               \
    /* Diff-test: 每提交一条，Spike 步进一条并比对 */                             \
    if (!spike.step()) {                                                          \
      fprintf(stderr, "[diff] Spike reached tohost, DUT still running\n");        \
      done = true;                                                                \
      rc = 4;                                                                     \
    } else {                                                                      \
      uint64_t ref_pc = spike.get_last_pc();                                     \
      uint32_t ref_insn = spike.get_last_insn();                                 \
      if (ref_pc != e.pc || ref_insn != e.insn) {                                \
        fprintf(stderr, "[diff] MISMATCH at order %llu:\n", (unsigned long long)e.order); \
        fprintf(stderr, "  DUT: pc=0x%016llx inst=0x%08x\n", (unsigned long long)e.pc, e.insn); \
        fprintf(stderr, "  REF: pc=0x%016llx inst=0x%08x\n", (unsigned long long)ref_pc, ref_insn); \
        done = true;                                                              \
        rc = 5;                                                                   \
      } else {                                                                    \
        /* 寄存器写回: DUT 的 rf_wen 且 rd != 0 才算一次写 */                      \
        auto rw = spike.get_reg_write();                                          \
        bool dut_w = e.rf_wen && e.rd_addr != 0;                                  \
        if (dut_w != rw.valid ||                                                  \
            (dut_w && (e.rd_addr != rw.rd || e.rd_wdata != rw.data))) {           \
          fprintf(stderr, "[diff] REG MISMATCH at order %llu pc=0x%016llx inst=0x%08x:\n", \
                  (unsigned long long)e.order, (unsigned long long)e.pc, e.insn); \
          fprintf(stderr, "  DUT: write=%d x%u=0x%016llx\n", dut_w, e.rd_addr,   \
                  (unsigned long long)e.rd_wdata);                                \
          fprintf(stderr, "  REF: write=%d x%d=0x%016llx\n", rw.valid, rw.rd,     \
                  (unsigned long long)rw.data);                                   \
          done = true;                                                            \
          rc = 6;                                                                 \
        } else {                                                                  \
          /* store: 把 Spike 的 (addr, size, 原始数据) 换算成 DUT 同样的形式:        \
             8 字节字内的字节掩码 + 按掩码清零的、已移位到位的数据 */                \
          auto mw = spike.get_mem_write();                                        \
          uint8_t r_mask = 0;                                                     \
          uint64_t r_data = 0;                                                    \
          if (mw.valid) {                                                         \
            r_mask = (uint8_t)((((1u << mw.size) - 1) << (mw.addr & 7)) & 0xff);  \
            r_data = (mw.data << (8 * (mw.addr & 7))) & byte_mask_to_bits(r_mask); \
          }                                                                       \
          if (e.mem_write != mw.valid ||                                          \
              (e.mem_write && (e.mem_addr != mw.addr || e.mem_wmask != r_mask ||  \
                               e.mem_wdata != r_data))) {                         \
            fprintf(stderr, "[diff] STORE MISMATCH at order %llu pc=0x%016llx inst=0x%08x:\n", \
                    (unsigned long long)e.order, (unsigned long long)e.pc, e.insn); \
            fprintf(stderr, "  DUT: store=%d addr=0x%llx mask=0x%02x data=0x%016llx\n", \
                    e.mem_write, (unsigned long long)e.mem_addr, e.mem_wmask,     \
                    (unsigned long long)e.mem_wdata);                             \
            fprintf(stderr, "  REF: store=%d addr=0x%llx mask=0x%02x data=0x%016llx\n", \
                    mw.valid, (unsigned long long)mw.addr, r_mask,                \
                    (unsigned long long)r_data);                                  \
            done = true;                                                          \
            rc = 8;                                                               \
          }                                                                       \
        }                                                                         \
      }                                                                           \
    }                                                                             \
  }
      SLOT(0)
      SLOT(1)
#undef SLOT
    }

    top->clock = 1;
    top->eval();
    tfp->dump(cycle * 2 + 1);
    // 寄存一拍后的响应
    top->io_imem_resp_valid = imem_rv;
    top->io_imem_resp_bits_data = imem_rd;
    top->io_dmem_resp_valid = dmem_rv;
    top->io_dmem_resp_bits_data = dmem_rd;
    top->eval();

    // 断言的 $fatal(fatalOnError 已关闭)会置 gotError 或 gotFinish; 用独立返回码标出,
    // 并照常走到下面的 tfp->close() 保存波形
    if (Verilated::gotError() || Verilated::gotFinish()) {
      fprintf(stderr, "[sim] assertion fired, stop\n");
      rc = 7;
      break;
    }

    if (done) break;
  }

  fprintf(stderr, "[sim] end: cycle=%llu commits=%llu rc=%d (0=pass 1=timeout 3=tohost!=1 4=ref-done 5=pc/insn-mismatch 6=reg-mismatch 7=assertion 8=store-mismatch)\n",
          (unsigned long long)cycle, (unsigned long long)order, rc);
  tfp->close();
  top->final();
  delete top;
  return rc;
}
