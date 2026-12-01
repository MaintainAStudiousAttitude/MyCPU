package MyCPU

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funspec.AnyFunSpec

import java.nio.file.{Files, Path, Paths}
import java.nio.file.StandardOpenOption.{APPEND, CREATE, TRUNCATE_EXISTING}
import scala.collection.mutable.ArrayBuffer

import MyCPU.common._

// CSR register behaviour of the interrupt CSRs, checked by a program that reads them back.
//  1. msip = 1 -> mip bit 3 becomes visible (loop until seen)
//  2. csrrw mip = all ones is ignored: mip reads 0x8 (MTIP 0 because mtimecmp resets to all ones)   fail code 3
//  3. csrrw mie = all ones: only MSIE/MTIE stick, mie reads 0x88                                    fail code 5
//  4. mie = 0, then mstatus = 8 reads MIE=1, MPIE=0 ((mstatus & 0x88) == 0x8)                         fail code 7
//  5. mstatus = 0x80 reads MIE=0, MPIE=1 ((mstatus & 0x88) == 0x80)                                 fail code 9
// tohost: 1 pass. A wrongly taken interrupt jumps to mtvec = 0 and shows up as a timeout.
//   ./mill MyCPU.test.testOnly MyCPU.CsrRegSpec
// env: CSRR_MAX_CYCLES (default 3000); results in sim-out/csrr-result.txt
class CsrRegSpec extends AnyFunSpec with ChiselSim {
  implicit val p: CoreParams = CoreParams(numRobEntries = 16, numIssueEntries = 8)
  implicit val tlp: TileLinkParams = TileLinkParams()

  private val tohostOff = 0x200
  private val maxCycles = sys.env.getOrElse("CSRR_MAX_CYCLES", "3000").toInt
  private val resultFile: Path =
    Paths.get(sys.env.getOrElse("MILL_WORKSPACE_ROOT", sys.props("user.dir"))).resolve("sim-out/csrr-result.txt")
  private def appendResult(line: String): Unit =
    Files.write(resultFile, (line + "\n").getBytes("UTF-8"), CREATE, APPEND)

  private def addi(rd: Int, rs1: Int, imm: Int): Long = ((imm & 0xFFF).toLong << 20) | (rs1 << 15) | (rd << 7) | 0x13
  private def andi(rd: Int, rs1: Int, imm: Int): Long = ((imm & 0xFFF).toLong << 20) | (rs1 << 15) | (7 << 12) | (rd << 7) | 0x13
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
  private val nop  = addi(0, 0, 0)
  private val loop = 0x6FL

  private def program(): Array[Long] = {
    val w = Array.fill[Long](0x400 / 4)(0L)
    var i = 0
    def emit(x: Long): Unit = { w(i) = x; i += 1 }
    val pending = ArrayBuffer[(Int, Int, Int)]()   // (word index, rs1 compared with x23, fail code)
    def chk(rs1: Int, code: Int): Unit = { pending += ((i, rs1, code)); emit(nop) }

    emit(lui(5, 0x2000))                    // x5 = msip
    emit(addi(26, 0, -1))
    emit(addi(27, 0, 1))
    emit(sd(27, 5))                         // msip = 1
    emit(csrrs(13, 0x344, 0))               // wait until mip.MSIP is visible
    emit(andi(14, 13, 8))
    emit(branch(0, 14, 0, -8))
    emit(csrrw(0, 0x344, 26))               // write mip = all ones (ignored)
    emit(csrrs(13, 0x344, 0))
    emit(addi(23, 0, 8)); chk(13, 3)
    emit(csrrw(0, 0x304, 26))               // mie = all ones
    emit(csrrs(13, 0x304, 0))
    emit(addi(23, 0, 0x88)); chk(13, 5)
    emit(csrrw(0, 0x304, 0))                // mie = 0 so enabling MIE cannot take an interrupt
    emit(addi(12, 0, 8))
    emit(csrrw(0, 0x300, 12))               // mstatus = 8 (MIE)
    emit(csrrs(13, 0x300, 0))
    emit(andi(14, 13, 0x88))
    emit(addi(23, 0, 8)); chk(14, 7)
    emit(addi(12, 0, 0x80))
    emit(csrrw(0, 0x300, 12))               // mstatus = 0x80 (MPIE)
    emit(csrrs(13, 0x300, 0))
    emit(andi(14, 13, 0x88))
    emit(addi(23, 0, 0x80)); chk(14, 9)
    emit(addi(7, 0, 1)); val a0 = i; emit(auipc(8, 0))
    emit(addi(8, 8, tohostOff - 4 * a0)); emit(sd(7, 8)); emit(loop)
    val failAt = scala.collection.mutable.Map[Int, Int]()
    for (code <- Seq(3, 5, 7, 9)) {
      failAt(code) = i
      emit(addi(7, 0, code)); val a = i; emit(auipc(8, 0))
      emit(addi(8, 8, tohostOff - 4 * a)); emit(sd(7, 8)); emit(loop)
    }
    for ((idx, rs1, code) <- pending) w(idx) = branch(1, rs1, 23, (failAt(code) - idx) * 4)
    require(i < tohostOff / 4)
    w
  }

  describe("interrupt CSRs") {
    it("mip is read-only, mie keeps only MSIE/MTIE, mstatus MIE/MPIE read back") {
      val failures = ArrayBuffer[String]()
      Files.createDirectories(resultFile.getParent)
      Files.write(resultFile, Array.emptyByteArray, CREATE, TRUNCATE_EXISTING)
      simulate(new TestHarness("")) { dut =>
        val w = program()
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
        if (!halted) { failures += "timeout"; appendResult(f"FAIL csr cycles=$cycles%-6d timeout") }
        else if (data != 1) { failures += s"tohost=$data"; appendResult(f"FAIL csr cycles=$cycles%-6d tohost=$data") }
        else appendResult(f"PASS csr cycles=$cycles%-6d")
      }
      assert(failures.isEmpty, s"${failures.length} failed: ${failures.mkString("; ")}")
    }
  }
}
