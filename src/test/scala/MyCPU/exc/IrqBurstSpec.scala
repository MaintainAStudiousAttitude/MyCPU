package MyCPU

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funspec.AnyFunSpec

import java.nio.file.{Files, Path, Paths}
import java.nio.file.StandardOpenOption.{APPEND, CREATE, TRUNCATE_EXISTING}
import scala.collection.mutable.ArrayBuffer

import MyCPU.common._

// Back-to-back timer interrupts. The handler re-arms mtimecmp = mtime + gap (gap = 20 + 3n) until it has run K times,
// then writes all ones. The main code is the store-heavy straight sequence of IrqExactSpec (24 x {addi x20; sd -> slot k}).
// After the sequence the main code requires x21 == K, x20 == 24 and memory slot k == k + 1.
// tohost: 1 pass, 3 x21 != K, 5 handler check failed, 7 x20 != 24, 9 memory slot mismatch.
//   ./mill MyCPU.test.testOnly MyCPU.IrqBurstSpec
// env: IRQB_MAX_CYCLES (default 12000), IRQB_ONLY (one case, e.g. 5); results in sim-out/irqb-result.txt
class IrqBurstSpec extends AnyFunSpec with ChiselSim {
  implicit val p: CoreParams = CoreParams(numRobEntries = 16, numIssueEntries = 8)
  implicit val tlp: TileLinkParams = TileLinkParams()

  private val handlerOff = 0x400
  private val dataOff    = 0x600
  private val tohostOff  = 0x700
  private val nIter      = 24
  private val kIrq       = 4
  private val maxCycles  = sys.env.getOrElse("IRQB_MAX_CYCLES", "12000").toInt
  private val resultFile: Path =
    Paths.get(sys.env.getOrElse("MILL_WORKSPACE_ROOT", sys.props("user.dir"))).resolve("sim-out/irqb-result.txt")
  private def appendResult(line: String): Unit =
    Files.write(resultFile, (line + "\n").getBytes("UTF-8"), CREATE, APPEND)

  private def addi(rd: Int, rs1: Int, imm: Int): Long = ((imm & 0xFFF).toLong << 20) | (rs1 << 15) | (rd << 7) | 0x13
  private def slli(rd: Int, rs1: Int, sh: Int): Long = (sh.toLong << 20) | (rs1 << 15) | (1 << 12) | (rd << 7) | 0x13
  private def sltiu(rd: Int, rs1: Int, imm: Int): Long = ((imm & 0xFFF).toLong << 20) | (rs1 << 15) | (3 << 12) | (rd << 7) | 0x13
  private def add(rd: Int, rs1: Int, rs2: Int): Long = (rs2.toLong << 20) | (rs1 << 15) | (rd << 7) | 0x33
  private def sub(rd: Int, rs1: Int, rs2: Int): Long = (0x20L << 25) | (rs2.toLong << 20) | (rs1 << 15) | (rd << 7) | 0x33
  private def lui(rd: Int, imm20: Int): Long = ((imm20 & 0xFFFFF).toLong << 12) | (rd << 7) | 0x37
  private def auipc(rd: Int, imm20: Int): Long = ((imm20 & 0xFFFFF).toLong << 12) | (rd << 7) | 0x17
  private def csrrw(rd: Int, csr: Int, rs1: Int): Long = (csr.toLong << 20) | (rs1 << 15) | (1 << 12) | (rd << 7) | 0x73
  private def csrrs(rd: Int, csr: Int, rs1: Int): Long = (csr.toLong << 20) | (rs1 << 15) | (2 << 12) | (rd << 7) | 0x73
  private def ldo(rd: Int, rs1: Int, off: Int): Long = ((off & 0xFFF).toLong << 20) | (rs1 << 15) | (3 << 12) | (rd << 7) | 0x03
  private def sdo(rs2: Int, rs1: Int, off: Int): Long =
    (((off >> 5) & 0x7F).toLong << 25) | (rs2.toLong << 20) | (rs1 << 15) | (3 << 12) | ((off & 0x1F) << 7) | 0x23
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

  private def program(n: Int): Array[Long] = {
    val w = Array.fill[Long](0x800 / 4)(0L)
    var i = 0
    def emit(x: Long): Unit = { w(i) = x; i += 1 }
    val pending = ArrayBuffer[(Int, Int, Int, Int)]()
    def bneFail(rs1: Int, rs2: Int, code: Int): Unit = { pending += ((i, rs1, rs2, code)); emit(nop) }

    emit(auipc(6, 0))
    emit(addi(6, 6, handlerOff))            // x6 = handler
    emit(csrrw(0, 0x305, 6))                // mtvec
    emit(lui(9, 0x2004))                    // x9 = mtimecmp address
    emit(lui(15, 0x200C))
    emit(addi(15, 15, -8))                  // x15 = mtime address (0x0200BFF8)
    emit(addi(18, 6, -handlerOff))          // x18 = program base
    emit(addi(30, 18, dataOff))             // x30 = data area
    emit(addi(27, 0, 1))
    emit(slli(27, 27, 63))
    emit(addi(27, 27, 7))                   // x27 = expected mcause (timer)
    emit(addi(26, 0, -1))                   // all ones
    emit(addi(28, 0, kIrq))                 // x28 = interrupts wanted
    emit(addi(29, 0, 20 + 3 * n))           // x29 = gap
    emit(addi(10, 0, 40))
    emit(sdo(10, 9, 0))                     // first interrupt at mtimecmp = 40
    emit(addi(11, 0, 0x80))
    emit(csrrw(0, 0x304, 11))               // mie.MTIE
    emit(addi(12, 0, 8))
    emit(csrrs(0, 0x300, 12))               // mstatus.MIE = 1
    for (k <- 0 until nIter) { emit(addi(20, 20, 1)); emit(sdo(20, 30, 8 * k)) }
    emit(addi(23, 0, 200))                  // give the remaining interrupts time to arrive
    emit(addi(23, 23, -1))
    emit(bne(23, 0, -4))
    emit(addi(23, 0, kIrq)); bneFail(21, 23, 3)
    emit(addi(23, 0, nIter)); bneFail(20, 23, 7)
    for (_ <- 0 until 16) emit(nop)
    for (k <- 0 until nIter) { emit(ldo(22, 30, 8 * k)); emit(addi(23, 0, k + 1)); bneFail(22, 23, 9) }
    emit(addi(7, 0, 1))
    def block(code: Int): Int = {
      val start = i
      emit(addi(7, 0, code)); emit(auipc(8, 0))
      emit(addi(8, 8, tohostOff - 4 * (i - 1)))
      emit(sdo(7, 8, 0)); emit(loop)
      start
    }
    emit(auipc(8, 0))                       // pass path
    emit(addi(8, 8, tohostOff - 4 * (i - 1)))
    emit(sdo(7, 8, 0)); emit(loop)
    val failAt = Map(3 -> block(3), 7 -> block(7), 9 -> block(9))
    for ((idx, rs1, rs2, code) <- pending) w(idx) = bne(rs1, rs2, (failAt(code) - idx) * 4)
    require(i < handlerOff / 4)
    require(dataOff >= 4 * i)

    var h = handlerOff / 4
    def hemit(x: Long): Unit = { w(h) = x; h += 1 }
    val f = 16                              // handler index of the fail block
    hemit(csrrs(13, 0x342, 0))              // 0 mcause
    hemit(csrrs(14, 0x341, 0))              // 1 mepc
    hemit(bne(13, 27, (f - 2) * 4))         // 2
    hemit(sub(19, 14, 18))                  // 3
    hemit(sltiu(19, 19, 1024))              // 4 mepc inside the program
    hemit(beq(19, 0, (f - 5) * 4))          // 5
    hemit(addi(21, 21, 1))                  // 6
    hemit(ldo(16, 15, 0))                   // 7 x16 = mtime
    hemit(add(16, 16, 29))                  // 8 + gap
    hemit(sdo(16, 9, 0))                    // 9 re-arm
    hemit(bne(21, 28, 8))                   // 10 not done: skip the disarm
    hemit(sdo(26, 9, 0))                    // 11 done: mtimecmp = all ones
    hemit(mret)                             // 12
    hemit(nop); hemit(nop); hemit(nop)      // 13..15
    hemit(addi(7, 0, 5))                    // 16 fail
    hemit(auipc(8, 0))                      // 17
    hemit(addi(8, 8, tohostOff - (handlerOff + 4 * 17)))
    hemit(sdo(7, 8, 0))                     // 19
    hemit(loop)                             // 20
    w
  }

  describe("back-to-back interrupts") {
    it("takes several timer interrupts in a row without losing or repeating instructions or stores") {
      val failures = ArrayBuffer[String]()
      Files.createDirectories(resultFile.getParent)
      Files.write(resultFile, Array.emptyByteArray, CREATE, TRUNCATE_EXISTING)
      simulate(new TestHarness("")) { dut =>
        for (n <- 0 until 16 if sys.env.get("IRQB_ONLY").forall(_ == n.toString)) {
          val w = program(n)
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
          val tag    = s"burst n=$n"
          if (!halted) { failures += s"$tag: timeout"; appendResult(f"FAIL $tag%-14s cycles=$cycles%-6d timeout") }
          else if (data != 1) { failures += s"$tag: tohost=$data"; appendResult(f"FAIL $tag%-14s cycles=$cycles%-6d tohost=$data") }
          else appendResult(f"PASS $tag%-14s cycles=$cycles%-6d")
        }
      }
      assert(failures.isEmpty, s"${failures.length} failed: ${failures.mkString("; ")}")
    }
  }
}
