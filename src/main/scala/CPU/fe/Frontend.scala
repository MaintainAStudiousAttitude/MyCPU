package MyCPU.fe

import chisel3._
import chisel3.util._
import chisel3.dontTouch

import MyCPU.common._

class FrontEndIO(implicit p: CoreParams) extends Bundle {
    val imem = new SimpleMemIO

    val fetch_packet = Decoupled(Vec(p.decodeWidth, new FetchPacket))

    val redirect_valid = Input(Bool())
    val redirect_pc = Input(UInt(p.xLen.W))

    val bpu_update = Flipped(Valid(new BpuUpdate))

}

class FrontEnd(implicit p: CoreParams)
    extends Module
    with MyCPU.common.constants.ScalaOpConsts
    with MyCPU.common.constants.RISCVConsts {
    val io = IO(new FrontEndIO)

    val fqEntries = 8
    val fq = Module(new Queue(Vec(p.fetchWidth, new FetchPacket), entries = fqEntries))

    fq.reset := reset.asBool || io.redirect_valid

    val pc_reg = RegInit("h8000_0000".U(p.xLen.W))

    // bp btb
    val btb_size = 64
    val idx_w = log2Ceil(btb_size)

    val btb_valid = RegInit(VecInit(Seq.fill(btb_size)(false.B)))
    val btb_tag = Reg(Vec(btb_size, UInt((p.xLen - idx_w - 3).W)))
    val btb_target = Reg(Vec(btb_size, UInt(p.xLen.W)))

    val btb_slot = Reg(Vec(btb_size, Bool()))

    val fetch_idx = pc_reg(idx_w + 2, 3)
    val fetch_tag = pc_reg(p.xLen - 1, idx_w + 3)

    // BTB is indexed by the 8-byte fetch packet, so an entry only says "the branch is in slot N".
    // When fetch starts at slot 1 (pc_reg(2) = 1, e.g. redirect to the fall-through of a slot-0 branch),
    // a slot-0 entry belongs to a branch before the fetch start and is never executed in this fetch.
    // Treating it as a hit would move pc_reg to the stale target while the enqueued packet says
    // "not taken", so the instructions after the packet get skipped. Ignore such entries.
    val btb_hit = btb_valid(fetch_idx) && (btb_tag(fetch_idx) === fetch_tag) &&
        !(pc_reg(2) && !btb_slot(fetch_idx))
    val pred_target = btb_target(fetch_idx)
    val pred_slot = btb_slot(fetch_idx)

    val if2_valid = RegInit(false.B)

    // IF2 holds a packet whose request is already issued and will enqueue next cycle,
    // so count it against the queue capacity before issuing another request.
    val fq_has_room = (fq.io.count +& if2_valid) < fqEntries.U
    val if1_ready = fq_has_room && io.imem.req.ready
    val if1_fire = if1_ready && !io.redirect_valid

    when(io.bpu_update.valid)
    {
        val up_pc = io.bpu_update.bits.pc
        val up_idx = up_pc(idx_w + 2, 3)
        val up_tag = up_pc(p.xLen - 1, idx_w + 3)

        // printf(p"[BTB-UPDATE] pc=0x${Hexadecimal(up_pc)} idx=${up_idx} taken=${io.bpu_update.bits.taken} target=0x${Hexadecimal(io.bpu_update.bits.target)}\n")

        btb_valid(up_idx) := io.bpu_update.bits.taken
        btb_tag(up_idx) := up_tag
        btb_target(up_idx) := io.bpu_update.bits.target
        btb_slot(up_idx) := up_pc(2)
    }

    io.imem.req.valid := if1_fire
    io.imem.req.bits.addr := pc_reg & (~7.U(p.xLen.W))
    io.imem.req.bits.cmd := MC_R.U // 假设你的常数里读命令叫这个
    io.imem.req.bits.size := MT_D.U // 64-bit Word
    io.imem.req.bits.data := 0.U

    when(io.redirect_valid) {
        pc_reg := io.redirect_pc // 优先级最高：后端纠错打断
    }.elsewhen(if1_fire && btb_hit) {
        pc_reg := pred_target
    }.elsewhen(if1_fire) {
        pc_reg := (pc_reg & (~7.U(p.xLen.W))) + 8.U // 正常顺序取指
    }

    val if2_pc_reg = RegEnable(pc_reg, if1_fire)
    if2_valid := if1_fire

    val if2_pred_taken = RegEnable(btb_hit, false.B, if1_fire)
    val if2_pred_target = RegEnable(pred_target, 0.U, if1_fire)
    val if2_pred_slot = RegEnable(pred_slot, false.B, if1_fire)

    val flush_in_flight = RegNext(io.redirect_valid, false.B) || io.redirect_valid

    val inst0 = io.imem.resp.bits.data(31, 0)
    val inst1 = io.imem.resp.bits.data(63, 32)

    val is_unaligned = if2_pc_reg(2)
    val inst0_valid = !is_unaligned

    fq.io.enq.valid := if2_valid && io.imem.resp.valid && !flush_in_flight

    val enq_drop = fq.io.enq.valid && !fq.io.enq.ready
    when(enq_drop) {
        printf(p"[FQ-DROP] if2_pc=0x${Hexadecimal(if2_pc_reg)} pred_taken=${if2_pred_taken}\n")
    }
    assert(!enq_drop, "fetch packet drop")

    val inst0_pred_taken = if2_pred_taken && (if2_pred_slot === false.B) && inst0_valid

    val inst1_valid = !inst0_pred_taken

    // [NEW] 取指未对齐检测: 分支目标低 2 位非零
    // RISC-V 要求指令地址 4 字节对齐, 否则触发 instruction address misaligned (cause=0)
    val pred_target_misaligned = if2_pred_target(1, 0) =/= 0.U

    fq.io.enq.bits(0).pc := if2_pc_reg & (~7.U(p.xLen.W))
    fq.io.enq.bits(0).inst := inst0
    fq.io.enq.bits(0).valid := inst0_valid
    fq.io.enq.bits(0).pred_taken := inst0_pred_taken
    fq.io.enq.bits(0).pred_target := if2_pred_target
    fq.io.enq.bits(0).exc := if2_pred_taken && pred_target_misaligned && inst0_pred_taken
    fq.io.enq.bits(0).exc_cause := 0.U  // instruction address misaligned

    fq.io.enq.bits(1).pc := (if2_pc_reg & (~7.U(p.xLen.W))) + 4.U
    fq.io.enq.bits(1).inst := inst1
    fq.io.enq.bits(1).valid := inst1_valid
    fq.io.enq.bits(1).pred_taken := if2_pred_taken && (if2_pred_slot === true.B) && inst1_valid
    fq.io.enq.bits(1).pred_target := if2_pred_target
    fq.io.enq.bits(1).exc := if2_pred_taken && pred_target_misaligned && (if2_pred_slot === true.B) && inst1_valid
    fq.io.enq.bits(1).exc_cause := 0.U  // instruction address misaligned

    dontTouch(fq.io.enq.bits)
    val cyc = RegInit(0.U(32.W))
    cyc := cyc + 1.U
    when(if1_fire) {

        printf(
          p"[IF1] cyc=$cyc pc=0x${Hexadecimal(pc_reg)} btb_hit=$btb_hit tgt=0x${Hexadecimal(pred_target)} slot=$pred_slot\n"
        )

    }
    when(fq.io.enq.valid) {

        printf(
          p"[FQ-ENQ] cyc=$cyc pc=0x${Hexadecimal(if2_pc_reg)} v0=${fq.io.enq.bits(0).valid} v1=${fq.io.enq.bits(1).valid} t0=${fq.io.enq.bits(0).pred_taken} t1=${fq.io.enq.bits(1).pred_taken}\n"
        )

    }
    when(if2_valid && !fq.io.enq.valid) {

        printf(
          p"[IF2-LOST] cyc=$cyc pc=0x${Hexadecimal(if2_pc_reg)} resp_valid=${io.imem.resp.valid} flush_in_flight=$flush_in_flight\n"
        )

    }
    when(io.redirect_valid) {

        printf(p"[REDIR] cyc=$cyc pc=0x${Hexadecimal(io.redirect_pc)}\n")
    }
    /*
    when(if1_fire && btb_hit) {
    printf(p"[BTB-HIT] pc=0x${Hexadecimal(pc_reg)} idx=${fetch_idx} target=0x${Hexadecimal(pred_target)} slot=${pred_slot}\n")
    }
    when(pc_reg === "h8000_0038".U){
        printf(p"[0038] pc=0x${Hexadecimal(pc_reg)} inst0_valid=${inst0_valid} inst1_valid=${inst1_valid} btb_hit=${btb_hit}\n")
    }
     */
    io.fetch_packet.valid := fq.io.deq.valid
    // 将 Queue 的单个元素包裹进 Vec(0) 发送给 Backend
    io.fetch_packet.bits := fq.io.deq.bits

    // 后端接收几条，队列就弹出几条
    fq.io.deq.ready := io.fetch_packet.ready
}
