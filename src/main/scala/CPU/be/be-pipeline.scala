package MyCPU.be

import chisel3._
import chisel3.util._

import MyCPU.common._

class BackEndIO(implicit p: CoreParams)
extends Bundle
{
    val from_frontend = Flipped(Decoupled(Vec(p.decodeWidth, new FetchPacket)))

    val redirect_valid = Output(Bool())
    val redirect_pc = Output(UInt(p.xLen.W))
    val commit_num = Output(UInt(2.W))

    val dmem = new SimpleMemIO

    // 中断电平输入 (来自 CLINT), 接到 CSR 的 mip
    val timer_irq = Input(Bool())
    val soft_irq  = Input(Bool())

    val bpu_update = Output(Valid(new BpuUpdate))

    val debug_commit      = Output(Vec(p.decodeWidth, new CommitDebug))
    val debug_commit_data = Output(Vec(p.decodeWidth, UInt(p.xLen.W)))
    val debug_store       = Output(Vec(p.decodeWidth, new StoreDebug))
}   

class BackEndTOP(implicit p: CoreParams)
extends Module
with MyCPU.common.constants.ScalaOpConsts
with MyCPU.common.constants.RISCVConsts
{
    val io = IO(new BackEndIO)

    val decode = Module(new DecodeUnit)
    val rename = Module(new RenameUnit)
    val rob = Module(new Rob)
    val issue = Module(new IssueQueue)
    val regread = Module(new RegRead)
    val prf = Module(new PRF)
    val alu = Module(new ALU_Unit)
    val lsu =Module(new LSU_Unit)
    val csr = Module(new CsrFile)

  val cdb = Wire(Vec(2, Valid(new CDBIO)))
  cdb(0) := DontCare
  cdb(1) := DontCare

  // --------------------------------------------------------
  // B. 级间连线: Frontend -> Decode -> Rename
  // --------------------------------------------------------
  decode.io.enq <> io.from_frontend

  rename.io.enq.valid := decode.io.deq.valid
  decode.io.deq.ready := rename.io.enq.ready
  rename.io.enq.bits := decode.io.deq.bits

  val dispatch_ready = rob.io.enq.ready && issue.io.enq.ready

  rename.io.deq.ready := dispatch_ready
  val dispatch_fire = rename.io.deq.valid && dispatch_ready
  
  rob.io.enq.valid := dispatch_fire
  issue.io.enq.valid := dispatch_fire

  // --------------------------------------------------------
  // 探针: 逐级跟踪包的流动, 定位 ROB 反压期间的丢包
  // --------------------------------------------------------
  val pcyc = RegInit(0.U(32.W))
  pcyc := pcyc + 1.U
  // 前端 -> Decode 入口
  when(io.from_frontend.valid) {
    printf(p"[BE-FE] cyc=$pcyc rdy=${io.from_frontend.ready} pc0=0x${Hexadecimal(io.from_frontend.bits(0).pc)} v0=${io.from_frontend.bits(0).valid} " +
      p"pc1=0x${Hexadecimal(io.from_frontend.bits(1).pc)} v1=${io.from_frontend.bits(1).valid}\n")
  }
  // Decode -> Rename
  when(decode.io.deq.valid) {
    printf(p"[BE-DEC] cyc=$pcyc rdy=${rename.io.enq.ready} pc0=0x${Hexadecimal(decode.io.deq.bits(0).pc)} v0=${decode.io.deq.bits(0).valid} " +
      p"pc1=0x${Hexadecimal(decode.io.deq.bits(1).pc)} v1=${decode.io.deq.bits(1).valid}\n")
  }
  // Rename -> ROB/IssueQueue (dispatch)
  when(rename.io.deq.valid) {
    printf(p"[BE-REN] cyc=$pcyc rob_rdy=${rob.io.enq.ready} iq_rdy=${issue.io.enq.ready} fire=$dispatch_fire " +
      p"pc0=0x${Hexadecimal(rename.io.deq.bits(0).pc)} v0=${rename.io.deq.bits(0).valid} " +
      p"pc1=0x${Hexadecimal(rename.io.deq.bits(1).pc)} v1=${rename.io.deq.bits(1).valid}\n")
  }
  // 反压来源: dispatch 不 ready 时记录是 ROB 还是 IssueQueue
  when(rename.io.deq.valid && !dispatch_ready) {
    printf(p"[BE-STALL] cyc=$pcyc rob_rdy=${rob.io.enq.ready} iq_rdy=${issue.io.enq.ready}\n")
  }

  for (w <- 0 until p.decodeWidth){
    rob.io.enq.bits(w) := rename.io.deq.bits(w)

    issue.io.enq.bits(w) := rename.io.deq.bits(w)
    issue.io.enq.bits(w).rob_idx := rob.io.rob_idx_alloc(w)
  }

  regread.io.iss_alu <> issue.io.iss_alu
  regread.io.iss_lsu <> issue.io.iss_lsu 
  
  prf.io.alu_req_rs1 := regread.io.prf_alu_req_rs1
  prf.io.alu_req_rs2 := regread.io.prf_alu_req_rs2
  regread.io.prf_alu_resp_rs1 := prf.io.alu_resp_rs1
  regread.io.prf_alu_resp_rs2 := prf.io.alu_resp_rs2
  
  prf.io.lsu_req_rs1 := regread.io.prf_lsu_req_rs1
  prf.io.lsu_req_rs2 := regread.io.prf_lsu_req_rs2
  regread.io.prf_lsu_resp_rs1 := prf.io.lsu_resp_rs1
  regread.io.prf_lsu_resp_rs2 := prf.io.lsu_resp_rs2
  

  alu.io.req <> regread.io.exe_alu
  lsu.io.req <> regread.io.exe_lsu

  io.dmem.req.valid      := lsu.io.dmem.req.valid
  io.dmem.req.bits       := lsu.io.dmem.req.bits
  lsu.io.dmem.req.ready  := io.dmem.req.ready

  lsu.io.dmem.resp.valid := io.dmem.resp.valid
  lsu.io.dmem.resp.bits  := io.dmem.resp.bits

  cdb(0) := alu.io.cdb
  cdb(1) := lsu.io.cdb 

  prf.io.wb_alu_valid := cdb(0).valid
  prf.io.wb_alu_pdst  := cdb(0).bits.p_rd
  prf.io.wb_alu_data  := cdb(0).bits.data

  prf.io.wb_lsu_valid := cdb(1).valid
  prf.io.wb_lsu_pdst  := cdb(1).bits.p_rd
  prf.io.wb_lsu_data  := cdb(1).bits.data

  // CSR: 提交点执行, rd 写回 PRF 并清 Rename 忙位
  csr.io.cmd       := rob.io.csr_cmd
  rob.io.csr_rdata := csr.io.rdata
  rob.io.csr_mtvec := csr.io.mtvec
  rob.io.csr_mepc  := csr.io.mepc

  // [NEW] 异常信息: ROB -> CSR (通用异常写 mepc/mcause/mtval)
  csr.io.exc_info := rob.io.exc_info

  // 中断: CLINT 电平 -> CSR (mip/mie 判断) -> ROB (提交点接受)
  csr.io.timer_irq := io.timer_irq
  csr.io.soft_irq  := io.soft_irq
  rob.io.irq_pending := csr.io.irq_pending
  rob.io.irq_cause   := csr.io.irq_cause

  prf.io.wb_csr_valid := rob.io.csr_wb_valid
  prf.io.wb_csr_pdst  := rob.io.csr_wb_pdst
  prf.io.wb_csr_data  := rob.io.csr_wb_data

  rename.io.csr_wb_valid := rob.io.csr_wb_valid
  rename.io.csr_wb_pdst  := rob.io.csr_wb_pdst
  
  issue.io.cdb   := cdb
  regread.io.cdb := cdb
  rob.io.cdb     := cdb
  rename.io.cdb  := cdb
  
  rename.io.commit_free := rob.io.commit_free
  //lsu.io.commit_store   := rob.io.commit_store(0) || rob.io.commit_store(1)
  lsu.io.commit_store := rob.io.commit_store

  // [CHANGED] flush 信号: 异常和 CSR 都会触发 s_walk, 不再有独立的 flush_pipeline
  // Issue 和 LSU 的 flush 改为监听异常或 CSR 重定向
  val any_flush = rob.io.exc_redirect_valid || rob.io.csr_fire
  issue.io.flush := any_flush
  lsu.io.flush := any_flush

  //lsu change age tag queue
  lsu.io.flush_mispredict   := issue.io.flush_mispredict
  lsu.io.mispredict_rob_idx := issue.io.mispredict_rob_idx
  lsu.io.rob_head_idx       := issue.io.rob_head_idx

  // fence.i 信号: LSU 的 committed store queue 状态 -> ROB
  rob.io.c_sq_empty := lsu.io.c_sq_empty

  // [CHANGED] 重定向优先级: CSR > 分支 > 异常
  io.redirect_valid := rob.io.csr_fire || alu.io.br_redirect || rob.io.exc_redirect_valid
  io.redirect_pc    := Mux(rob.io.csr_fire, rob.io.csr_redirect_pc,
                           Mux(alu.io.br_redirect, alu.io.br_redirect_pc,
                               rob.io.exc_redirect_pc))

  rob.io.br_res := alu.io.br_res

  rename.io.rbk_active     := rob.io.rbk_active
  rename.io.rbk_valid      := rob.io.rbk_valid
  rename.io.rbk_l_rd       := rob.io.rbk_l_rd
  rename.io.rbk_p_rd       := rob.io.rbk_p_rd
  rename.io.rbk_stale_p_rd := rob.io.rbk_stale_p_rd

  // csr_fire 时以 head_idx 为基准杀伤: younger 即除 CSR 自己外的全部
  issue.io.flush_mispredict := (alu.io.br_res.bits.mispredicted && alu.io.br_res.valid) || rob.io.csr_fire
  issue.io.mispredict_rob_idx := Mux(rob.io.csr_fire, rob.io.rob_head_idx, alu.io.br_res.bits.rob_idx)
  issue.io.rob_head_idx := rob.io.rob_head_idx

  io.bpu_update := rob.io.bpu_update

  io.commit_num := rob.io.commit_num

  //difftest 
  io.debug_commit := rob.io.debug_commit
  io.debug_store  := lsu.io.dbg_store
  for (w <- 0 until p.decodeWidth) {
        // 把 ROB 要提交的物理寄存器号给 PRF
        prf.io.debug_commit_req_p_rd(w) := rob.io.debug_commit(w).p_rd
        // 把 PRF 吐出来的数据接给外部
        io.debug_commit_data(w) := prf.io.debug_commit_resp_data(w)
  }

}