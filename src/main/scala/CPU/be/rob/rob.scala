package MyCPU.be

import chisel3._
import chisel3.util._
import chisel3.dontTouch

import MyCPU.common._

class RobIO(implicit p: CoreParams) extends Bundle {
    // alloc
    val enq = Flipped(Decoupled(Vec(p.decodeWidth, new MicroOp)))

    val rob_idx_alloc = Output(Vec(p.decodeWidth, UInt(p.robBits.W)))

    // write back
    val cdb = Flipped(Vec(2, Valid(new CDBIO)))
    // commit
    val commit_free = Output(Vec(p.decodeWidth, Valid(UInt(p.pRegBits.W))))

    val commit_store = Output(Vec(p.decodeWidth, Valid(UInt(p.robBits.W))))

    // ROB roll back
    val br_res = Flipped(Valid(new BranchResolution))

    val rbk_active = Output(Bool())
    val rbk_valid = Output(Bool())
    val rbk_l_rd = Output(UInt(p.lRegBits.W))
    val rbk_p_rd = Output(UInt(p.pRegBits.W))
    val rbk_stale_p_rd = Output(UInt(p.pRegBits.W))

    val rob_head_idx = Output(UInt(p.robBits.W))

    val commit_num = Output(UInt(2.W))

    // CSR 提交点执行 (提交后冲刷重取)
    val csr_cmd          = Output(new CsrCmd)
    val csr_rdata        = Input(UInt(p.xLen.W))
    val csr_mtvec        = Input(UInt(p.xLen.W))       // ecall 的跳转目标
    val csr_mepc         = Input(UInt(p.xLen.W))       // mret 的跳转目标
    val csr_fire         = Output(Bool())              // 同时作为杀伤/重定向的触发
    val csr_redirect_pc  = Output(UInt(p.xLen.W))      // ecall→mtvec, mret→mepc, 其余 pc+4
    val csr_wb_valid     = Output(Bool())              // rd 写回 PRF + 清 Rename 忙位
    val csr_wb_pdst      = Output(UInt(p.pRegBits.W))
    val csr_wb_data      = Output(UInt(p.xLen.W))

    // fence.i 信号: committed store queue 是否为空
    val c_sq_empty       = Input(Bool())

    // 异常重定向 (通用异常: 非法指令等)
    val exc_redirect_valid = Output(Bool())
    val exc_redirect_pc    = Output(UInt(p.xLen.W))
    val exc_info           = Output(new ExcInfo)

    // 中断: 来自 CSR 文件, ROB 在提交点接受 (队头指令不提交, mepc = 队头 PC)
    val irq_pending        = Input(Bool())
    val irq_cause          = Input(UInt(p.xLen.W))

    val debug_commit = Output(Vec(p.decodeWidth, new CommitDebug))

    // test
    val bpu_update = Output(Valid(new BpuUpdate))

    // difftest tv
    // val commit_valid = Output(Bool())
    // val commit_pc = Output(Bool())
    // val commit_inst = Output(Bool())
    // val commit_l_rp
    // val commit_rd_wen
    // val commit_result = Output(UInt())

}

//class RobEntry(implicit p: CoreParams)
//extends Bundle
//{
//    val busy = Bool()   //entry valid
//    val complete = Bool()   //unit complete
//    val exception = Bool() //exception
//    val uop = new MicroOp //microOp
//
//}

class Rob(implicit p: CoreParams)
    extends Module
    with MyCPU.common.constants.ScalaOpConsts
    with MyCPU.common.constants.RISCVConsts {
    val io = IO(new RobIO)

    val rob_busy = RegInit(VecInit(Seq.fill(p.numRobEntries)(false.B)))
    val rob_complete = RegInit(VecInit(Seq.fill(p.numRobEntries)(false.B)))
    val rob_exc = RegInit(VecInit(Seq.fill(p.numRobEntries)(false.B)))
    val rob_exc_cause = RegInit(VecInit(Seq.fill(p.numRobEntries)(0.U(p.xLen.W))))
    val rob_exc_tval = RegInit(VecInit(Seq.fill(p.numRobEntries)(0.U(p.xLen.W))))  // [NEW] mtval 值
    val rob_inst_valid = RegInit(VecInit(Seq.fill(p.numRobEntries)(false.B)))

    val rob_rf_wen = RegInit(VecInit(Seq.fill(p.numRobEntries)(false.B)))
    val rob_is_store = RegInit(VecInit(Seq.fill(p.numRobEntries)(false.B)))
    val rob_is_csr = RegInit(VecInit(Seq.fill(p.numRobEntries)(false.B)))
    val rob_stale_p_rd = RegInit(VecInit(Seq.fill(p.numRobEntries)(0.U(p.pRegBits.W))))

    val rob_l_rd = RegInit(VecInit(Seq.fill(p.numRobEntries)(0.U(p.lRegBits.W))))
    val rob_p_rd = RegInit(VecInit(Seq.fill(p.numRobEntries)(0.U(p.pRegBits.W))))

    val ptrWidth = p.robBits + 1

    val head = RegInit(0.U(ptrWidth.W))
    val tail = RegInit(0.U(ptrWidth.W))

    val head_idx = head(ptrWidth - 2, 0)
    val tail_idx = tail(ptrWidth - 2, 0)

    val rob_is_branch = RegInit(VecInit(Seq.fill(p.numRobEntries)(false.B)))
    val rob_br_taken = Reg(Vec(p.numRobEntries, Bool()))
    val rob_br_target = Reg(Vec(p.numRobEntries, UInt(p.xLen.W)))
    val rob_br_pc = Reg(Vec(p.numRobEntries, UInt(p.xLen.W)))

    def wrapInc(ptr: UInt, offset: UInt): UInt = {
        val sum = ptr + offset
        val width = log2Ceil(p.numRobEntries)
        sum(width - 1, 0)
    }

    // =========================================================
    // ROB 回滚状态机 (s_walk)
    // =========================================================
    val s_normal :: s_walk :: Nil = Enum(2)
    val state = RegInit(s_normal)

    val walk_ptr = Reg(UInt(ptrWidth.W))
    val target_ptr = Reg(UInt(ptrWidth.W))

    def restore_phase(idx: UInt, current_head: UInt): UInt = {
        val h_phase = current_head(ptrWidth - 1)
        val h_idx = current_head(ptrWidth - 2, 0)
        val phase = Mux(idx >= h_idx, h_phase, ~h_phase)
        Cat(phase, idx)
    }

    val incoming_ptr = restore_phase(io.br_res.bits.rob_idx, head)
    val incoming_age = incoming_ptr - head
    val target_age = target_ptr - head
    val is_older = incoming_age < target_age

    val is_walking = (state === s_walk)
    val walk_idx = walk_ptr(ptrWidth - 2, 0)

    // 中断回滚期间 (含 exc_redirect 拍) 忽略分支误预测: 中断的 target_ptr = head-1, 年龄回绕成最大值,
    // 否则任何误预测分支都会被当成更老而改走回滚目标, 使队头到该分支之间的指令不被回滚却又从 mepc 重执行
    val irq_redirect = RegInit(false.B)   // 当前 exc_redirect 是中断引起的: 该拍不提交队头
    // 思路 (IMEM_STALL=8 下 rv64ui-p-addi 挂死的根因): 回滚推进/完成块必须放在 br_res 块之前。
    // Chisel 里后写的赋值覆盖先写的。若回滚最后一拍 (walk_ptr === target_ptr) 同拍到达一个更老的误预测,
    // 原顺序下 br_res 块写的 state := s_walk / target_ptr / walk_ptr 会被完成块的 state := s_normal 覆盖,
    // 这次误预测在 ROB 里丢失: issue queue 已按它杀掉更年轻的项, 前端也已重定向, 但 ROB 里这些项没被回滚,
    // 一直 busy 且永远不会写回, 头部卡死。现在先放推进/完成块, br_res 块在后, 靠 last-connect 取得优先级,
    // 回滚会以新目标从 tail-1 重新走 (已回滚的项重走, 幂等性靠 rbk_valid 要求 rob_busy: is_rbk_clear 只清 busy 不清 rf_wen)。
    when(is_walking) {
        when(walk_ptr === target_ptr) {
            state := s_normal
            tail := target_ptr + 1.U
        }.otherwise {
            walk_ptr := walk_ptr - 1.U
        }
    }

    when(io.br_res.valid && io.br_res.bits.mispredicted && !irq_redirect) {
        when(state === s_normal || is_older) {
            state := s_walk
            target_ptr := incoming_ptr
            walk_ptr := tail - 1.U
        }
    }

    io.rbk_active := is_walking
    // 思路: 加 rob_busy 条件使重走幂等。回滚被更老的误预测打断后会从 tail-1 重新走, 已回滚的项 busy 已被
    // is_rbk_clear 清掉, 若只看 rf_wen 会把它们的 p_rd/stale_p_rd 再还给 rename 一次 (空闲表重复释放, RAT 错乱)。
    io.rbk_valid := is_walking && rob_busy(walk_idx) && rob_rf_wen(walk_idx) && (walk_ptr =/= target_ptr)
    io.rbk_l_rd := rob_l_rd(walk_idx)
    io.rbk_p_rd := rob_p_rd(walk_idx)
    io.rbk_stale_p_rd := rob_stale_p_rd(walk_idx)

    // (回滚推进/完成块已上移到 br_res 块之前, 原因见 br_res 块上方的注释)

    // =========================================================
    // 提前计算 Commit 数量，打通读写竞争的壁垒！
    // =========================================================
    val head_0 = head_idx
    val head_1 = wrapInc(head_idx, 1.U)

    val u0_busy = rob_busy(head_0)
    val u0_complete = rob_complete(head_0)
    val u0_exc = rob_exc(head_0)
    val u0_is_csr = rob_is_csr(head_0)

    val u1_busy = rob_busy(head_1)
    val u1_complete = rob_complete(head_1)
    val u1_exc = rob_exc(head_1)
    val u1_is_csr = rob_is_csr(head_1)

    val can_commit_0 = u0_busy && u0_complete
    // CSR 必须单独占 slot 0 提交: 前一条是 CSR 或后一条是 CSR 时都不双提交
    val can_commit_1 = can_commit_0 && !u0_exc && !u0_is_csr && u1_busy && u1_complete && !u1_exc && !u1_is_csr

    // csr_fire: 包括 CSR 指令和 fence.i
    // fence.i 需要等 committed store queue 排空后才能提交并冲刷前端
    // ebreak 不走 csr_fire, 它触发异常
    // 注: csr_inst 和 csr_is_fencei 的定义在 debug_rob_inst 初始化之后(第 400 行附近)
    val csr_can_fire = can_commit_0 && u0_is_csr && !u0_exc && !is_walking
    val csr_fire = WireDefault(false.B)  // 后续赋值

    // CSR 提交后: 回滚它后面所有指令, CSR 项自己保留 (同拍提交, 回滚结束时 tail = head_new)
    // 必须放在 br_res 触发块之后, 靠 last-connect 取得优先级
    when(csr_fire) {
        state := s_walk
        target_ptr := head
        walk_ptr := tail - 1.U
    }

    // =========================================================
    // 异常处理: 触发 s_walk 回滚后续指令, 异常指令保留并提交
    // =========================================================
    // ebreak 通过 FC_CSR 路径但要触发异常: 检测到 ebreak 时设置 exc_cause=3
    // 注: head_inst 的定义在 debug_rob_inst 初始化之后(第 400 行附近)
    val ebreak_at_head = WireDefault(false.B)  // 后续赋值

    val exc_at_head = (can_commit_0 && u0_exc && !is_walking) || ebreak_at_head
    val exc_redirect = RegInit(false.B)
    val exc_redirect_pc_reg = Reg(UInt(p.xLen.W))

    // 中断在提交点接受: 队头已完成且不带异常、不是 CSR 指令 (CSR 先执行, 下一条再接受), 且不在回滚/重定向拍
    // 与同步异常的区别: 队头指令不提交, 回滚目标取 head-1 使队头也被回滚, 结束时 tail = head
    val irq_at_head  = io.irq_pending && can_commit_0 && rob_inst_valid(head_0) && !u0_exc && !u0_is_csr &&
                       !is_walking && !exc_redirect && state === s_normal

    // 异常触发回滚 (优先级: 最低, 会被 csr_fire 和 br_res 覆盖)
    when(exc_at_head && state === s_normal) {
        state := s_walk
        target_ptr := head          // 异常指令保留
        walk_ptr := tail - 1.U
        exc_redirect := true.B
        exc_redirect_pc_reg := io.csr_mtvec
    }

    // exc_redirect 只保持一拍 (回滚期间清除)
    when(exc_redirect && state === s_normal) {
        exc_redirect := false.B
        irq_redirect := false.B
    }

    // 中断触发回滚: irq_at_head 排除了 exc_redirect 拍, 与上面的清除不冲突
    when(irq_at_head) {
        state := s_walk
        target_ptr := head - 1.U     // 队头也要回滚
        walk_ptr := tail - 1.U
        exc_redirect := true.B
        exc_redirect_pc_reg := io.csr_mtvec
        irq_redirect := true.B
    }

    io.exc_redirect_valid := exc_redirect
    io.exc_redirect_pc := exc_redirect_pc_reg

    // 异常信息输出 (后续在 rob_pc 初始化之后赋值)
    val exc_info_valid = WireDefault(false.B)
    val exc_info_cause = WireDefault(0.U(p.xLen.W))
    val exc_info_pc = WireDefault(0.U(p.xLen.W))
    val exc_info_tval = WireDefault(0.U(p.xLen.W))
    io.exc_info.valid := exc_info_valid
    io.exc_info.cause := exc_info_cause
    io.exc_info.pc := exc_info_pc
    io.exc_info.tval := exc_info_tval

    val commit_count = WireInit(0.U(2.W))

    when(is_walking) {
        commit_count := 0.U
    }.elsewhen(exc_redirect) {
        // 异常指令在回滚完成后提交 (exc_redirect 保持一拍); 中断时队头已被回滚, 不提交
        commit_count := Mux(irq_redirect, 0.U, 1.U)
    }.elsewhen(exc_at_head) {
        // 触发拍: 异常指令不在此拍提交, 留到 exc_redirect 拍提交一次, 避免双提交使 head 越过 tail
        commit_count := 0.U
    }.elsewhen(irq_at_head) {
        // 中断触发拍: 队头不提交
        commit_count := 0.U
    }.elsewhen(can_commit_1) {
        commit_count := 2.U
    }.elsewhen(can_commit_0) {
        commit_count := 1.U
    }

    // =========================================================
    // 同周期信用前推 (Early-Credit Forwarding) 的空间计算
    // =========================================================
    val count = tail - head

    // 【核心修复】：扣除本拍即将 Commit 腾出的空间
    val effective_count = count - commit_count

    val is_full = (effective_count === p.numRobEntries.U)
    val is_empty = (effective_count === 0.U)
    // 根据扣减后的真实空间判断是否能进 2 条指令
    val has_space = effective_count <= (p.numRobEntries.U - 2.U)

    // irq_at_head: 触发拍同样不能分配, 否则这一拍进来的指令落在 walk_ptr 起点之外, 不会被回滚
    // 思路 (IMEM_STALL=8 下 ExcRollbackSpec illegal/ebreak nops=1 挂死的根因): 同步异常触发拍 (exc_at_head) 也必须堵 dispatch。
    // 触发拍 is_walking 仍为 0, 若这一拍 enq 一个包, 它落在 tail/tail+1, 而回滚从触发时的 tail-1 出发不含它们;
    // 随后回滚完成 tail := target_ptr + 1 把它们从 ROB 丢掉, head 却会越过 tail (head=8 tail=7), 指针错乱后挂死。
    // 与中断的 irq_at_head 是同一个窗口。
    io.enq.ready := has_space && !is_walking && !csr_fire && !irq_at_head && !exc_at_head
    val do_alloc = io.enq.valid && io.enq.ready
    val alloc_count = Mux(do_alloc, 2.U, 0.U)

    val tail_0 = tail_idx
    val tail_1 = wrapInc(tail_idx, 1.U)
    io.rob_idx_alloc(0) := tail_0
    io.rob_idx_alloc(1) := tail_1

    // dector
    val rcyc = RegInit(0.U(32.W))
    rcyc := rcyc + 1.U
    // 反压探针: 上游有数据但 ROB 不接收, 同时给出原因
    when(io.enq.valid && !io.enq.ready) {
        printf(
          p"[ROB-STALL] cyc=$rcyc head=$head tail=$tail count=$count commit_n=$commit_count eff=$effective_count " +
            p"has_space=$has_space is_full=$is_full walking=$is_walking\n"
        )
    }
    // ROB 接近满时每拍打印一次, 观察反压前后的占用变化 (ready 变化的边沿)
    val prev_enq_ready = RegNext(io.enq.ready, true.B)
    when(prev_enq_ready =/= io.enq.ready) {
        printf(
          p"[ROB-READY-EDGE] cyc=$rcyc ready=${io.enq.ready} (prev=$prev_enq_ready) count=$count eff=$effective_count " +
            p"walking=$is_walking enq_valid=${io.enq.valid}\n"
        )
    }
    when(do_alloc) {
        printf(
          p"[ROB-ALLOC] cyc=$rcyc i0=$tail_0 pc0=0x${Hexadecimal(io.enq.bits(0).pc)} v0=${io.enq.bits(0).valid} i1=$tail_1 pc1=0x${Hexadecimal(io.enq.bits(1).pc)} v1=${io.enq.bits(1).valid}\n"
        )
    }
    when(io.br_res.valid && io.br_res.bits.mispredicted) {
        printf(
          p"[ROB-MISP] cyc=$rcyc rob_idx=${io.br_res.bits.rob_idx} head=$head_idx tail=$tail_idx " +
            p"head_ptr=$head tail_ptr=$tail state=$state is_older=$is_older " +
            p"incoming_ptr=$incoming_ptr target_ptr=$target_ptr\n"
        )
    }
    // 回滚过程探针: 每个 walk 周期打印一次
    when(is_walking) {
        printf(
          p"[ROB-WALK] cyc=$rcyc walk_ptr=$walk_ptr target_ptr=$target_ptr tail=$tail head=$head " +
            p"rbk_valid=${io.rbk_valid} l_rd=${io.rbk_l_rd} p_rd=${io.rbk_p_rd} stale=${io.rbk_stale_p_rd} " +
            p"done=${walk_ptr === target_ptr} new_tail=${target_ptr + 1.U}\n"
        )
    }

    // 更新指针
    head := head + commit_count
    when(!is_walking) {
        tail := tail + alloc_count
    }

    // =========================================================
    // ROB 阵列更新
    // =========================================================
    val debug_rob_inst = RegInit(VecInit(Seq.fill(p.numRobEntries)(0.U(32.W))))
    val rob_pc = RegInit(VecInit(Seq.fill(p.numRobEntries)(0.U(p.xLen.W))))
    val rob_result = RegInit(VecInit(Seq.fill(p.numRobEntries)(0.U(p.xLen.W))))

    // n=1 时 pc1/iv1 指向的是下一项,并未提交
    when(commit_count =/= 0.U) {
        printf(
          p"[ROB-CMT] cyc=$rcyc n=$commit_count h0=$head_0 pc0=0x${Hexadecimal(rob_pc(head_0))} iv0=${rob_inst_valid(head_0)} h1=$head_1 pc1=0x${Hexadecimal(rob_pc(head_1))} iv1=${rob_inst_valid(head_1)} " +
            p"head=$head tail=$tail count=$count state=$state " +
            p"b0=$u0_busy c0=$u0_complete e0=$u0_exc b1=$u1_busy c1=$u1_complete e1=$u1_exc\n"
        )
    }

    for (i <- 0 until p.numRobEntries) {
        val i_u = i.U

        val is_alloced_0 = do_alloc && (tail_0 === i_u)
        val is_alloced_1 = do_alloc && (tail_1 === i_u)
        val is_alloc = is_alloced_0 || is_alloced_1

        val alloc_uop = Mux(is_alloced_0, io.enq.bits(0), io.enq.bits(1))

        val is_commited_0 = (commit_count >= 1.U) && (head_0 === i_u)
        val is_commited_1 = (commit_count === 2.U) && (head_1 === i_u)
        val is_this_commit = is_commited_0 || is_commited_1

        val is_rbk_clear = is_walking && (walk_ptr =/= target_ptr) && (i_u === walk_idx)

        val is_wb_0 = io.cdb(0).valid && (io.cdb(0).bits.rob_idx === i_u)
        val is_wb_1 = io.cdb(1).valid && (io.cdb(1).bits.rob_idx === i_u)
        val is_wb = is_wb_0 || is_wb_1
        val wb_exc = (is_wb_0 && io.cdb(0).bits.exc) || (is_wb_1 && io.cdb(1).bits.exc)
        // test
        val wb_cdb = Mux(is_wb_0, io.cdb(0).bits, io.cdb(1).bits)
        val wb_is_branch = wb_cdb.is_branch
        val wb_br_taken = wb_cdb.br_taken
        val wb_br_target = wb_cdb.br_target
        val wb_br_pc = wb_cdb.br_pc

        rob_busy(i) := Mux(
          is_alloc,
          true.B,
          Mux(is_this_commit || is_rbk_clear, false.B, rob_busy(i))
        )

        val init_complete = !alloc_uop.valid
        rob_complete(i) := Mux(is_alloc, init_complete, Mux(is_wb, true.B, rob_complete(i)))
        rob_exc(i) := Mux(
          is_alloc,
          alloc_uop.exception,
          Mux(is_wb, rob_exc(i) || wb_exc, rob_exc(i))
        )
        // [NEW] 记录异常原因 (alloc 时)
        rob_exc_cause(i) := Mux(is_alloc, alloc_uop.exc_cause, rob_exc_cause(i))
        rob_exc_tval(i) := Mux(is_alloc, alloc_uop.exc_tval, rob_exc_tval(i))  // [NEW] 记录 mtval
        rob_rf_wen(i) := Mux(is_alloc, alloc_uop.rf_wen && alloc_uop.valid, rob_rf_wen(i))
        rob_is_store(i) := Mux(
          is_alloc,
          alloc_uop.mem_cmd === MC_W.U && alloc_uop.valid,
          rob_is_store(i)
        )
        rob_stale_p_rd(i) := Mux(is_alloc, alloc_uop.stale_p_rd, rob_stale_p_rd(i))
        rob_is_csr(i) := Mux(is_alloc, alloc_uop.fu_code === FC_CSR.U && alloc_uop.valid, rob_is_csr(i))

        rob_l_rd(i) := Mux(is_alloc, alloc_uop.l_rd, rob_l_rd(i))
        rob_p_rd(i) := Mux(is_alloc, alloc_uop.p_rd, rob_p_rd(i))

        debug_rob_inst(i) := Mux(is_alloc, alloc_uop.inst, debug_rob_inst(i))
        rob_pc(i) := Mux(is_alloc, alloc_uop.pc, rob_pc(i))
        // 专门给 Difftest 增加空泡判断
        rob_inst_valid(i) := Mux(is_alloc, alloc_uop.valid, rob_inst_valid(i))

        val wb_data = Mux(is_wb_0, io.cdb(0).bits.data, io.cdb(1).bits.data)
        rob_result(i) := Mux(is_wb, wb_data, rob_result(i))
        // test
        rob_is_branch(i) := Mux(
          is_alloc,
          false.B,
          Mux(is_wb && wb_is_branch, true.B, rob_is_branch(i))
        )
        rob_br_taken(i) := Mux(is_wb && wb_is_branch, wb_br_taken, rob_br_taken(i))
        rob_br_target(i) := Mux(is_wb && wb_is_branch, wb_br_target, rob_br_target(i))
        rob_br_pc(i) := Mux(is_wb && wb_is_branch, wb_br_pc, rob_br_pc(i))
        /*
        when (is_this_commit){
            printf(p"[ROB-commit] slot=$i busy=${rob_busy(i)} complete=${rob_complete(i)} pc=0x${Hexadecimal(rob_pc(i))} inst=0x${Hexadecimal(debug_rob_inst(i))}\n")
        }
         */
    }
    dontTouch(debug_rob_inst)

    // =========================================================
    // 输出引脚组装
    // =========================================================
    val cmt0_fire = commit_count >= 1.U
    io.commit_free(0).valid := cmt0_fire && rob_rf_wen(head_0) && (rob_stale_p_rd(head_0) =/= 0.U)
    io.commit_free(0).bits := rob_stale_p_rd(head_0)

    // Store Commit 通知 LSU
    io.commit_store(0).valid := cmt0_fire && rob_is_store(head_0)
    io.commit_store(0).bits := head_0

    val cmt1_fire = commit_count === 2.U
    io.commit_free(1).valid := cmt1_fire && rob_rf_wen(head_1) && (rob_stale_p_rd(head_1) =/= 0.U)
    io.commit_free(1).bits := rob_stale_p_rd(head_1)

    io.commit_store(1).valid := cmt1_fire && rob_is_store(head_1)
    io.commit_store(1).bits := head_1

    io.rob_head_idx := head_idx
    io.commit_num := commit_count

    // CSR 提交点执行
    // fence.i 通过 decode 标记为 FC_CSR,在此识别并等 store queue 排空后冲刷前端
    val csr_inst = debug_rob_inst(head_0)
    val csr_is_sys   = csr_inst(14, 12) === 0.U      // 非 CSR 读写的 SYSTEM 指令
    val csr_is_ecall = csr_is_sys && csr_inst(31, 20) === 0.U
    val csr_is_mret  = csr_is_sys && csr_inst(31, 20) === "h302".U
    val csr_is_ebreak = csr_is_sys && csr_inst(31, 20) === 1.U  // ebreak: inst[31:20]=0x001
    // fence.i: funct7[6:0]=0000001, funct3[2:0]=001, rs1=00000, rd=00000
    val csr_is_fencei = csr_inst(31, 25) === "b0000001".U && csr_inst(14, 12) === 1.U &&
                        csr_inst(19, 15) === 0.U && csr_inst(11, 7) === 0.U

    // [NEW] ebreak 检测 (用于异常处理)
    ebreak_at_head := can_commit_0 && u0_is_csr && csr_is_ebreak && !is_walking

    // 完成 csr_fire 的赋值: fence.i 需要等 c_sq_empty, ebreak 不走 csr_fire
    csr_fire := csr_can_fire && !csr_is_ebreak && Mux(csr_is_fencei, io.c_sq_empty, true.B)

    io.csr_cmd.valid   := csr_fire
    io.csr_cmd.addr    := csr_inst(31, 20)
    io.csr_cmd.op      := csr_inst(13, 12)
    io.csr_cmd.operand := rob_result(head_0)
    io.csr_cmd.wen     := csr_inst(13, 12) === CsrOp.RW.U || csr_inst(19, 15) =/= 0.U
    io.csr_cmd.ecall   := csr_is_ecall
    io.csr_cmd.mret    := csr_is_mret
    io.csr_cmd.pc      := rob_pc(head_0)

    io.csr_fire         := csr_fire
    io.csr_redirect_pc  := Mux(csr_is_ecall, io.csr_mtvec,
                               Mux(csr_is_mret, io.csr_mepc,
                                   Mux(csr_is_ebreak, io.csr_mtvec, rob_pc(head_0) + 4.U)))
    io.csr_wb_valid     := csr_fire && rob_rf_wen(head_0) && (rob_p_rd(head_0) =/= 0.U)
    io.csr_wb_pdst      := rob_p_rd(head_0)
    io.csr_wb_data      := io.csr_rdata

    io.bpu_update.valid := cmt0_fire && rob_is_branch(head_0)
    io.bpu_update.bits.taken := rob_br_taken(head_0)
    io.bpu_update.bits.target := rob_br_target(head_0)
    io.bpu_update.bits.pc := rob_br_pc(head_0)

    // Difftest 调试总线输出
    io.debug_commit(0).valid := cmt0_fire && rob_inst_valid(head_0)
    io.debug_commit(0).pc := rob_pc(head_0)
    io.debug_commit(0).inst := debug_rob_inst(head_0)
    io.debug_commit(0).l_rd := rob_l_rd(head_0)
    io.debug_commit(0).p_rd := rob_p_rd(head_0)
    io.debug_commit(0).rf_wen := rob_rf_wen(head_0)
    io.debug_commit(0).wdata := Mux(csr_fire, io.csr_rdata, rob_result(head_0))

    io.debug_commit(1).valid := cmt1_fire && rob_inst_valid(head_1)
    io.debug_commit(1).pc := rob_pc(head_1)
    io.debug_commit(1).inst := debug_rob_inst(head_1)
    io.debug_commit(1).l_rd := rob_l_rd(head_1)
    io.debug_commit(1).p_rd := rob_p_rd(head_1)
    io.debug_commit(1).rf_wen := rob_rf_wen(head_1)
    io.debug_commit(1).wdata := rob_result(head_1)

    // [NEW] 异常信息输出 (现在 rob_pc 已初始化)
    // ebreak 特殊处理: cause=3, 其他异常使用 rob_exc_cause 的值
    // mtval: 取指未对齐填目标地址、非法指令填指令本身、其他填 tval
    // 中断: cause 来自 CSR (最高位为 1), mepc = 队头 PC (回滚后要重新执行的指令), mtval = 0
    exc_info_valid := (exc_at_head && state === s_normal) || irq_at_head
    exc_info_cause := Mux(irq_at_head, io.irq_cause, Mux(ebreak_at_head, 3.U, rob_exc_cause(head_0)))
    exc_info_pc := rob_pc(head_0)
    exc_info_tval := Mux(irq_at_head, 0.U, rob_exc_tval(head_0))  // 取指未对齐地址或非法指令本身


}
