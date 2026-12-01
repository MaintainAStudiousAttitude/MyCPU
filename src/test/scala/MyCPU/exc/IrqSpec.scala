package MyCPU

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funspec.AnyFunSpec

import java.nio.file.{Files, Path, Paths}
import java.nio.file.StandardOpenOption.{APPEND, CREATE, TRUNCATE_EXISTING}
import scala.collection.mutable.ArrayBuffer

import MyCPU.common._

// Core interrupt path: one timer or software interrupt taken in a busy loop, then mret back into the loop.
// The handler checks mcause (interrupt bit + 7 or 3) and that mepc lies inside the program, clears the source
// (mtimecmp = all ones / msip = 0), counts itself in x21 and returns. The main code leaves the loop once x21 != 0
// and reports pass only if exactly one interrupt was taken.
// n shifts the timing: timer uses mtimecmp = 60 + 8n, soft inserts n nops before the msip store.
//   ./mill MyCPU.test.testOnly MyCPU.IrqSpec
// env: IRQ_MAX_CYCLES (default 5000), IRQ_ONLY (run one case, e.g. soft:4); results in sim-out/irq-result.txt
// tohost: 1 = pass, 3 = two interrupts taken, 5 = handler check failed (mcause or mepc)
class IrqSpec extends AnyFunSpec with ChiselSim {
  implicit val p: CoreParams = CoreParams(numRobEntries = 16, numIssueEntries = 8)
  implicit val tlp: TileLinkParams = TileLinkParams()

  private val handlerOff = 0x100
  private val tohostOff  = 0x200
  private val maxCycles  = sys.env.getOrElse("IRQ_MAX_CYCLES", "5000").toInt
  private val resultFile: Path =
    Paths.get(sys.env.getOrElse("MILL_WORKSPACE_ROOT", sys.props("user.dir"))).resolve("sim-out/irq-result.txt")
  private def appendResult(line: String): Unit =
    Files.write(resultFile, (line + "\n").getBytes("UTF-8"), CREATE, APPEND)

  private def addi(rd: Int, rs1: Int, imm: Int): Long = ((imm & 0xFFF).toLong << 20) | (rs1 << 15) | (rd << 7) | 0x13
  private def slli(rd: Int, rs1: Int, sh: Int): Long = (sh.toLong << 20) | (rs1 << 15) | (1 << 12) | (rd << 7) | 0x13
  private def sltiu(rd: Int, rs1: Int, imm: Int): Long = ((imm & 0xFFF).toLong << 20) | (rs1 << 15) | (3 << 12) | (rd << 7) | 0x13
  private def sub(rd: Int, rs1: Int, rs2: Int): Long = (0x20L << 25) | (rs2.toLong << 20) | (rs1 << 15) | (rd << 7) | 0x33
  private def lui(rd: Int, imm20: Int): Long = ((imm20 & 0xFFFFF).toLong << 12) | (rd << 7) | 0x37
  private def auipc(rd: Int, imm20: Int): Long = ((imm20 & 0xFFFFF).toLong << 12) | (rd << 7) | 0x17
  private def csrrw(rd: Int, csr: Int, rs1: Int): Long = (csr.toLong << 20) | (rs1 << 15) | (1 << 12) | (rd << 7) | 0x73
  private def csrrs(rd: Int, csr: Int, rs1: Int): Long = (csr.toLong << 20) | (rs1 << 15) | (2 << 12) | (rd << 7) | 0x73
  private def sd(rs2: Int, rs1: Int): Long = (rs2.toLong << 20) | (rs1 << 15) | (3 << 12) | 0x23
  private def branch(f3: Int, rs1: Int, rs2: Int, off: Int): Long = {
    val o = off & 0x1FFF
    (((o >> 12) & 1).toLong << 31) | (((o >> 5) & 0x3F).toLong << 25) | (rs2.toLong << 20) | (rs1 << 15) |
      (f3 << 12) | (((o >> 1) & 0xF).toLong << 8) | (((o >> 11) & 1).toLong << 7) | 0x63
  }
  private def beq(rs1: Int, rs2: Int, off: Int): Long = branch(0, rs1, rs2, off)
  private def bne(rs1: Int, rs2: Int, off: Int): Long = branch(1, rs1, rs2, off)
  private val nop  = addi(0, 0, 0)
  private val loop = 0x6FL
  private val mret = 0x30200073L

  private def program(timer: Boolean, n: Int): Array[Long] = {
    val w = Array.fill[Long](0x400 / 4)(0L)
    var i = 0
    def emit(x: Long): Unit = { w(i) = x; i += 1 }
    val cause = if (timer) 7 else 3
    emit(auipc(6, 0))
    emit(addi(6, 6, handlerOff))            // x6 = handler
    emit(csrrw(0, 0x305, 6))                // mtvec
    emit(lui(5, 0x2000))                    // x5 = CLINT base (msip)
    emit(lui(9, 0x2004))                    // x9 = mtimecmp
    emit(addi(27, 0, 1))
    emit(slli(27, 27, 63))
    emit(addi(27, 27, cause))               // x27 = expected mcause
    emit(addi(18, 6, -handlerOff))          // x18 = program base
    if (timer) {
      emit(addi(25, 9, 0))                  // handler clears mtimecmp
      emit(addi(26, 0, -1))
      emit(addi(10, 0, 60 + 8 * n))
      emit(sd(10, 9))                       // mtimecmp = 60 + 8n
      emit(addi(11, 0, 0x80))               // MTIE
    } else {
      emit(addi(25, 5, 0))                  // handler clears msip
      emit(addi(26, 0, 0))
      emit(addi(11, 0, 0x8))                // MSIE
    }
    emit(csrrw(0, 0x304, 11))               // mie
    emit(addi(12, 0, 8))
    emit(csrrs(0, 0x300, 12))               // mstatus.MIE = 1
    if (!timer) {
      for (_ <- 0 until n) emit(nop)
      emit(addi(28, 0, 1))
      emit(sd(28, 5))                       // msip = 1
    }
    emit(addi(20, 20, 1))                   // busy loop
    emit(beq(21, 0, -4))
    emit(addi(23, 21, -1))
    emit(slli(23, 23, 1))
    emit(addi(7, 23, 1))                    // 1 iff exactly one interrupt
    emit(auipc(8, 0))
    emit(addi(8, 8, tohostOff - 4 * (i - 1)))
    emit(sd(7, 8))
    emit(loop)
    require(i < handlerOff / 4)

    var h = handlerOff / 4
    def hemit(x: Long): Unit = { w(h) = x; h += 1 }
    val f = 12                              // handler index of the fail block
    hemit(csrrs(13, 0x342, 0))              // 0 mcause
    hemit(csrrs(14, 0x341, 0))              // 1 mepc
    hemit(sd(26, 25))                       // 2 clear the interrupt source
    hemit(bne(13, 27, (f - 3) * 4))         // 3
    hemit(sub(19, 14, 18))                  // 4 mepc - base
    hemit(sltiu(19, 19, 256))               // 5 inside the program?
    hemit(beq(19, 0, (f - 6) * 4))          // 6
    hemit(addi(21, 21, 1))                  // 7
    hemit(mret)                             // 8
    while (h < handlerOff / 4 + f) hemit(nop)   // 9..11 pad up to the fail block
    hemit(addi(7, 0, 5))                    // 12 fail (5 = handler check failed; 3 = two interrupts taken)
    hemit(auipc(8, 0))                      // 13
    hemit(addi(8, 8, tohostOff - (handlerOff + 4 * (f + 1))))
    hemit(sd(7, 8))                         // 15
    hemit(loop)                             // 16
    w
  }

  describe("core interrupt path") {
    it("takes one timer and one software interrupt at many timings and returns with mret") {
      val failures = ArrayBuffer[String]()
      Files.createDirectories(resultFile.getParent)
      Files.write(resultFile, Array.emptyByteArray, CREATE, TRUNCATE_EXISTING)
      simulate(new TestHarness("")) { dut =>
        for ((kind, timer) <- Seq(("timer", true), ("soft", false)); n <- 0 until 16 if sys.env.get("IRQ_ONLY").forall(_ == s"$kind:$n")) {
          val w = program(timer, n)
          val words = (0 until w.length / 2).map(k => BigInt(w(2 * k) & 0xFFFFFFFFL) | (BigInt(w(2 * k + 1) & 0xFFFFFFFFL) << 32))

          dut.io.soft_reset.poke(true.B)
          dut.io.load_valid.poke(false.B)
          dut.clock.step(2)
          dut.io.load_valid.poke(true.B)
          for ((d, i) <- words.zipWithIndex) {
            dut.io.load_addr.poke(i.U(17.W))
            dut.io.load_data.poke(d.U(64.W))
            dut.clock.step()
          }
          dut.io.load_valid.poke(false.B)
          dut.io.tohost_addr.poke((0x80000000L + tohostOff).U(64.W))

          dut.io.soft_reset.poke(false.B)
          var cycles = 0
          while (!dut.io.halt.peek().litToBoolean && cycles < maxCycles) { dut.clock.step(); cycles += 1 }

          val halted = dut.io.halt.peek().litToBoolean
          val data   = dut.io.tohost_data.peek().litValue
          val tag    = s"$kind n=$n"
          if (!halted) { failures += s"$tag: timeout"; appendResult(f"FAIL $tag%-14s cycles=$cycles%-6d timeout") }
          else if (data != 1) { failures += s"$tag: tohost=$data"; appendResult(f"FAIL $tag%-14s cycles=$cycles%-6d tohost=$data") }
          else appendResult(f"PASS $tag%-14s cycles=$cycles%-6d")
        }
      }
      assert(failures.isEmpty, s"${failures.length} failed: ${failures.mkString("; ")}")
    }
  }
}
