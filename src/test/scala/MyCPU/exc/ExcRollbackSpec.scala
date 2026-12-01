package MyCPU

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funspec.AnyFunSpec

import java.nio.file.{Files, Path, Paths}
import java.nio.file.StandardOpenOption.{APPEND, CREATE, TRUNCATE_EXISTING}
import scala.collection.mutable.ArrayBuffer

import MyCPU.common._

// Directed test for the "exception fires while younger instructions are being dispatched" window.
// Program: set mtvec, x5 = 1, N nops, a faulting instruction, then wrong-path `addi x5, x0, 99`.
// The handler passes (tohost = 1) only if x5 is still 1, i.e. the wrong-path RAT updates were rolled back.
// Sweeping N moves the cycle in which the fault reaches the ROB head against the dispatch stream.
//   ./mill MyCPU.test.testOnly MyCPU.ExcRollbackSpec
class ExcRollbackSpec extends AnyFunSpec with ChiselSim {
  implicit val p: CoreParams = CoreParams(numRobEntries = 16, numIssueEntries = 8)
  implicit val tlp: TileLinkParams = TileLinkParams()

  private val base       = 0x80000000L
  private val handlerOff = 0x100
  private val tohostOff  = 0x200
  private val maxCycles  = sys.env.getOrElse("EXC_MAX_CYCLES", "3000").toInt
  // EXC_CASES=illegal:0,ebreak:3 runs only the listed cases
  private val onlyCases   = sys.env.get("EXC_CASES").map(_.split(",").map(_.trim).toSet)
  private val resultFile: Path =
    Paths.get(sys.env.getOrElse("MILL_WORKSPACE_ROOT", sys.props("user.dir"))).resolve("sim-out/exc-result.txt")
  private def appendResult(line: String): Unit =
    Files.write(resultFile, (line + "\n").getBytes("UTF-8"), CREATE, APPEND)

  // RV encodings
  private def addi(rd: Int, rs1: Int, imm: Int): Long = ((imm & 0xFFF).toLong << 20) | (rs1 << 15) | (rd << 7) | 0x13
  private def auipc(rd: Int, imm20: Int): Long = ((imm20 & 0xFFFFF).toLong << 12) | (rd << 7) | 0x17
  private def csrrw(rd: Int, csr: Int, rs1: Int): Long = (csr.toLong << 20) | (rs1 << 15) | (1 << 12) | (rd << 7) | 0x73
  private def sd(rs2: Int, rs1: Int): Long = (rs2.toLong << 20) | (rs1 << 15) | (3 << 12) | 0x23
  private def bne12(rs1: Int, rs2: Int): Long = (rs2.toLong << 20) | (rs1 << 15) | (1 << 12) | (6 << 8) | 0x63 // offset +12
  private val nop  = addi(0, 0, 0)
  private val loop = 0x6FL // jal x0, 0

  private def program(nNops: Int, fault: Long): Array[Long] = {
    val w = Array.fill[Long](0x400 / 4)(0L)
    var i = 0
    def emit(x: Long): Unit = { w(i) = x; i += 1 }
    emit(auipc(6, 0))
    emit(addi(6, 6, handlerOff - 0))   // x6 = handler address (auipc is at offset 0)
    emit(csrrw(0, 0x305, 6))           // mtvec = handler
    emit(addi(5, 0, 1))                // x5 = 1
    for (_ <- 0 until nNops) emit(nop)
    emit(fault)
    for (_ <- 0 until 12) emit(addi(5, 0, 99))  // wrong path
    require(i < handlerOff / 4)

    var h = handlerOff / 4
    def hemit(x: Long): Unit = { w(h) = x; h += 1 }
    hemit(addi(7, 0, 1))
    hemit(auipc(8, 0))                 // x8 = handler + 4
    hemit(addi(8, 8, tohostOff - handlerOff - 4))
    hemit(bne12(5, 7))                 // x5 != 1 -> fail
    hemit(sd(7, 8))                    // pass: tohost = 1
    hemit(loop)
    hemit(addi(7, 0, 3))               // fail: tohost = 3
    hemit(sd(7, 8))
    hemit(loop)
    w
  }

  describe("exception rollback vs. same-cycle dispatch") {
    it("restores x5 for every fault alignment") {
      val failures = ArrayBuffer[String]()
      Files.createDirectories(resultFile.getParent)
      Files.write(resultFile, Array.emptyByteArray, CREATE, TRUNCATE_EXISTING)
      simulate(new TestHarness("")) { dut =>
        for ((fname, fault) <- Seq(("illegal", 0L), ("ebreak", 0x00100073L)); n <- 0 until 16
             if onlyCases.forall(_.contains(s"$fname:$n"))) {
          val w = program(n, fault)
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
          dut.io.tohost_addr.poke((base + tohostOff).U(64.W))

          dut.io.soft_reset.poke(false.B)
          var cycles = 0
          while (!dut.io.halt.peek().litToBoolean && cycles < maxCycles) { dut.clock.step(); cycles += 1 }

          val halted = dut.io.halt.peek().litToBoolean
          val data   = dut.io.tohost_data.peek().litValue
          val tag    = s"$fname nops=$n"
          if (!halted) { failures += s"$tag: timeout"; appendResult(f"FAIL $tag%-16s cycles=$cycles%-6d timeout") }
          else if (data != 1) { failures += s"$tag: tohost=$data"; appendResult(f"FAIL $tag%-16s cycles=$cycles%-6d tohost=$data") }
          else appendResult(f"PASS $tag%-16s cycles=$cycles%-6d")
        }
      }
      assert(failures.isEmpty, s"${failures.length} failed: ${failures.mkString("; ")}")
    }
  }
}
