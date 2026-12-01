package MyCPU.fe

import chisel3._
import chisel3.util._
import chisel3.dontTouch

import MyCPU.common._

// One in-flight fetch request: what the response has to be paired with
class FetchTag(implicit p: CoreParams) extends Bundle {
    val pc = UInt(p.xLen.W)
    val pred_taken = Bool()
    val pred_target = UInt(p.xLen.W)
    val pred_slot = Bool()
    val kill = Bool()  // set by a redirect: the response is consumed but dropped
}

class FrontEndIO(implicit p: CoreParams, tlp: TileLinkParams) extends Bundle {
    val imem = new TileLinkC

    val fetch_packet = Decoupled(Vec(p.decodeWidth, new FetchPacket))

    val redirect_valid = Input(Bool())
    val redirect_pc = Input(UInt(p.xLen.W))

    val bpu_update = Flipped(Valid(new BpuUpdate))

}

class FrontEnd(inflight: Int = 4)(implicit p: CoreParams, tlp: TileLinkParams)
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

    require(isPow2(inflight) && inflight >= 2, "inflight must be a power of 2")
    val tagBits = log2Ceil(inflight)

    val mgr = Module(new TileLinkManager(tagBits))
    io.imem <> mgr.io.tl

    // In-flight fetch table used as a FIFO: imem responses are assumed to return in order (checked by an assert)
    val tbl = Reg(Vec(inflight, new FetchTag))
    val enq_ptr = RegInit(0.U(tagBits.W))
    val deq_ptr = RegInit(0.U(tagBits.W))
    val inflight_cnt = RegInit(0.U(log2Ceil(inflight + 1).W))

    // Requests in flight (including ones killed by a redirect) count against the queue capacity,
    // so every response can be enqueued and resp.ready can stay high.
    val fq_has_room = (fq.io.count +& inflight_cnt) < fqEntries.U
    // A one-entry flow queue sits in front of the manager: req.valid is raised from our own state only (it never
    // waits for downstream ready), and a request that is not accepted yet is held stable (address, tag) even if a
    // redirect changes pc_reg. A held request still goes out after a redirect; its table entry is killed, so the
    // response is dropped. The queue is not reset on redirect for that reason.
    val reqq = Module(new Queue(new TLMgrReq(tagBits), 1, flow = true))
    val if1_valid = fq_has_room && (inflight_cnt < inflight.U) && !io.redirect_valid
    val if1_fire = reqq.io.enq.fire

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

    reqq.io.enq.valid := if1_valid
    reqq.io.enq.bits.opcode := TLOpcodeA.Get
    reqq.io.enq.bits.param := 0.U
    reqq.io.enq.bits.size := 3.U  // 8 bytes
    reqq.io.enq.bits.address := pc_reg & (~7.U(p.xLen.W))
    reqq.io.enq.bits.mask := Fill(tlp.maskBitsCalc, 1.U)
    reqq.io.enq.bits.data := 0.U
    reqq.io.enq.bits.tag := enq_ptr
    mgr.io.req <> reqq.io.deq

    when(io.redirect_valid) {
        pc_reg := io.redirect_pc // 优先级最高：后端纠错打断
    }.elsewhen(if1_fire && btb_hit) {
        pc_reg := pred_target
    }.elsewhen(if1_fire) {
        pc_reg := (pc_reg & (~7.U(p.xLen.W))) + 8.U // 正常顺序取指
    }

    // Record the request in the in-flight table
    when(if1_fire) {
        tbl(enq_ptr).pc := pc_reg
        tbl(enq_ptr).pred_taken := btb_hit
        tbl(enq_ptr).pred_target := pred_target
        tbl(enq_ptr).pred_slot := pred_slot
        tbl(enq_ptr).kill := false.B
        enq_ptr := enq_ptr + 1.U
    }
    // A redirect invalidates every request already in flight: responses are still consumed, but dropped
    // (no request is issued in a redirect cycle, so this never collides with the write above)
    when(io.redirect_valid) {
        for (i <- 0 until inflight) { tbl(i).kill := true.B }
    }

    val resp = mgr.io.resp
    resp.ready := true.B
    val head = tbl(deq_ptr)
    val if2_pc_reg = head.pc
    val if2_pred_taken = head.pred_taken
    val if2_pred_target = head.pred_target
    val if2_pred_slot = head.pred_slot
    val resp_killed = head.kill || io.redirect_valid

    when(resp.fire) { deq_ptr := deq_ptr + 1.U }
    inflight_cnt := inflight_cnt + if1_fire.asUInt - resp.fire.asUInt

    assert(!resp.valid || resp.bits.tag === deq_ptr, "imem response out of order")
    assert(!(resp.valid && resp.bits.denied && !resp_killed), "imem access denied")

    val inst0 = resp.bits.data(31, 0)
    val inst1 = resp.bits.data(63, 32)

    val is_unaligned = if2_pc_reg(2)
    val inst0_valid = !is_unaligned

    fq.io.enq.valid := resp.valid && !resp_killed && !resp.bits.denied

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
    when(resp.fire && !fq.io.enq.valid) {

        printf(
          p"[IF2-LOST] cyc=$cyc pc=0x${Hexadecimal(if2_pc_reg)} killed=$resp_killed\n"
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
