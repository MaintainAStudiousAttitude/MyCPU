package MyCPU.be

import chisel3._
import chisel3.util._

import MyCPU.common._

object CsrAddr {
    val MSTATUS   = 0x300
    val MISA      = 0x301
    val MEDELEG   = 0x302
    val MIDELEG   = 0x303
    val MIE       = 0x304
    val MTVEC     = 0x305
    val MSCRATCH  = 0x340
    val MEPC      = 0x341
    val MCAUSE    = 0x342
    val MTVAL     = 0x343
    val MIP       = 0x344
    val MHARTID   = 0xF14
    // 占位: 读写保持, 无副作用
    val SATP      = 0x180
    val STVEC     = 0x105
    val PMPCFG0   = 0x3A0
    val PMPADDR0  = 0x3B0
    val MNSTATUS  = 0x744
}

// 取自 funct3[1:0]
object CsrOp {
    val RW = 1
    val RS = 2
    val RC = 3
}

class CsrCmd(implicit p: CoreParams) extends Bundle {
    val valid   = Bool()           // 提交点执行本条 CSR 指令
    val addr    = UInt(12.W)
    val op      = UInt(2.W)
    val operand = UInt(p.xLen.W)   // rs1 值或 zimm (来自 rob_result)
    val wen     = Bool()           // RS/RC 且 rs1 索引/zimm 为 0 时为 false
    val ecall   = Bool()           // 提交点执行 ecall: 写 mepc/mcause, 更新 mstatus
    val mret    = Bool()           // 提交点执行 mret: 恢复 mstatus
    val pc      = UInt(p.xLen.W)   // 当前指令 PC (ecall 写入 mepc)
}

class CsrFileIO(implicit p: CoreParams) extends Bundle {
    val cmd   = Input(new CsrCmd)
    val rdata = Output(UInt(p.xLen.W))   // 旧值, 组合读, 与 cmd.valid 无关
    val mtvec = Output(UInt(p.xLen.W))   // trap 入口 (已清低 2 位, 仅 direct 模式)
    val mepc  = Output(UInt(p.xLen.W))   // mret 返回地址

    // [NEW] 异常信息: 从 ROB 流入, 在异常提交时写 mepc/mcause/mtval
    val exc_info = Input(new ExcInfo)    // 异常信息 (valid/cause/pc/tval)

    // 中断: 电平输入来自 CLINT, 输出给 ROB 在提交点接受
    val timer_irq   = Input(Bool())      // CLINT mtime >= mtimecmp -> mip.MTIP
    val soft_irq    = Input(Bool())      // CLINT msip -> mip.MSIP
    val irq_pending = Output(Bool())     // mstatus.MIE && (mip & mie) != 0
    val irq_cause   = Output(UInt(p.xLen.W))  // 最高位为 1; MSI=3, MTI=7, 软件中断优先
}

class CsrFile(implicit p: CoreParams) extends Module {
    val io = IO(new CsrFileIO)

    // 有语义的 CSR
    val mie_bit   = RegInit(false.B)               // mstatus.MIE
    val mpie_bit  = RegInit(false.B)               // mstatus.MPIE
    val mtvec     = RegInit(0.U(p.xLen.W))
    val mscratch  = RegInit(0.U(p.xLen.W))
    val mepc      = RegInit(0.U(p.xLen.W))
    val mcause    = RegInit(0.U(p.xLen.W))
    val mtval     = RegInit(0.U(p.xLen.W))
    val msie_bit  = RegInit(false.B)               // mie.MSIE (bit 3)
    val mtie_bit  = RegInit(false.B)               // mie.MTIE (bit 7)

    // mie: 只实现 MSIE/MTIE; mip: 只读, 直接反映 CLINT 的电平输入 (MSIP=bit3, MTIP=bit7)
    val mie_reg = Cat(0.U((p.xLen - 8).W), mtie_bit, 0.U(3.W), msie_bit, 0.U(3.W))
    val mip_reg = Cat(0.U((p.xLen - 8).W), io.timer_irq, 0.U(3.W), io.soft_irq, 0.U(3.W))

    // mstatus: 只有 M 态, MPP 恒为 2'b11; 其余字段 (FS/XS/SD/UXL/SXL...) 恒 0
    val mstatus = Cat(0.U((p.xLen - 13).W), 3.U(2.W), 0.U(3.W), mpie_bit, 0.U(3.W), mie_bit, 0.U(3.W))
    // RV64I: MXL=2 (bit 63:62 = 10), Extensions 仅 I (bit 8)
    val misa = Cat(2.U(2.W), 0.U((p.xLen - 2 - 9).W), 1.U(1.W), 0.U(8.W))

    // 占位 CSR: 读写保持
    val placeholders = Seq(
        CsrAddr.MEDELEG -> RegInit(0.U(p.xLen.W)),
        CsrAddr.MIDELEG  -> RegInit(0.U(p.xLen.W)),
        CsrAddr.SATP     -> RegInit(0.U(p.xLen.W)),
        CsrAddr.STVEC    -> RegInit(0.U(p.xLen.W)),
        CsrAddr.PMPCFG0  -> RegInit(0.U(p.xLen.W)),
        CsrAddr.PMPADDR0 -> RegInit(0.U(p.xLen.W)),
        CsrAddr.MNSTATUS -> RegInit(0.U(p.xLen.W))
    )

    // ---- 读 ----
    val read_table = Seq(
        CsrAddr.MSTATUS  -> mstatus,
        CsrAddr.MISA     -> misa,
        CsrAddr.MTVEC    -> mtvec,
        CsrAddr.MSCRATCH -> mscratch,
        CsrAddr.MEPC     -> mepc,
        CsrAddr.MCAUSE   -> mcause,
        CsrAddr.MTVAL    -> mtval,
        CsrAddr.MIE      -> mie_reg,
        CsrAddr.MIP      -> mip_reg,
        CsrAddr.MHARTID  -> 0.U(p.xLen.W)
    ) ++ placeholders
    val old = MuxLookup(io.cmd.addr, 0.U(p.xLen.W))(read_table.map { case (a, r) => a.U(12.W) -> r })
    io.rdata := old
    io.mtvec := mtvec & ~(3.U(p.xLen.W))
    io.mepc  := mepc

    // ---- 中断挂起判断 ----
    // 只在 mstatus.MIE=1 且 mip & mie 非零时挂起; 软件中断 (MSI, cause 3) 优先于定时器中断 (MTI, cause 7)
    val msi_pend = io.soft_irq  && msie_bit
    val mti_pend = io.timer_irq && mtie_bit
    io.irq_pending := mie_bit && (msi_pend || mti_pend)
    io.irq_cause   := Cat(1.U(1.W), Mux(msi_pend, 3.U((p.xLen - 1).W), 7.U((p.xLen - 1).W)))

    // ---- 写 ----
    val new_val = MuxLookup(io.cmd.op, io.cmd.operand)(Seq(
        CsrOp.RW.U -> io.cmd.operand,
        CsrOp.RS.U -> (old | io.cmd.operand),
        CsrOp.RC.U -> (old & ~io.cmd.operand)
    ))

    when(io.cmd.valid && io.cmd.wen) {
        switch(io.cmd.addr) {
            is(CsrAddr.MSTATUS.U) {
                mie_bit  := new_val(3)
                mpie_bit := new_val(7)
            }
            is(CsrAddr.MIE.U) {
                msie_bit := new_val(3)
                mtie_bit := new_val(7)
            }
            is(CsrAddr.MTVEC.U)    { mtvec    := new_val & ~2.U(p.xLen.W) }   // MODE 只留 bit0
            is(CsrAddr.MSCRATCH.U) { mscratch := new_val }
            is(CsrAddr.MEPC.U)     { mepc     := new_val & ~3.U(p.xLen.W) }   // 无 C 扩展, 4 字节对齐
            is(CsrAddr.MCAUSE.U)   { mcause   := new_val }
            is(CsrAddr.MTVAL.U)    { mtval    := new_val }
        }
        for ((a, r) <- placeholders) {
            when(io.cmd.addr === a.U) { r := new_val }
        }
    }

    // ---- trap / mret: 与上面的 CSR 写互斥 (ecall/mret 的 wen 恒为 false) ----
    when(io.cmd.valid && io.cmd.ecall) {
        mepc     := io.cmd.pc
        mcause   := 11.U(p.xLen.W)      // Environment call from M-mode
        mtval    := 0.U
        mpie_bit := mie_bit
        mie_bit  := false.B
    }
    when(io.cmd.valid && io.cmd.mret) {
        mie_bit  := mpie_bit
        mpie_bit := true.B
    }

    // [NEW] 异常处理: 通用异常(非法指令等)在 ROB 提交时写 mepc/mcause/mtval
    // 优先级: 异常 < ecall < mret(后面的会覆盖前面的)
    when(io.exc_info.valid) {
        mepc   := io.exc_info.pc
        mcause := io.exc_info.cause
        mtval  := io.exc_info.tval
        // 异常也要更新 mstatus: MPIE <- MIE, MIE <- 0
        mpie_bit := mie_bit
        mie_bit  := false.B
    }
}
