package MyCPU

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funspec.AnyFunSpec

import java.nio.file.{Files, Path, Paths}
import java.nio.file.StandardOpenOption.{APPEND, CREATE, TRUNCATE_EXISTING}
import scala.collection.mutable.ArrayBuffer

import MyCPU.common._

// 用法 (先运行 scripts/build_isa_hex.sh):
//   ./mill MyCPU.test.testOnly MyCPU.IsaSpec
// 环境变量:
//   ISA_DIR        hex 目录 (默认 <workspace>/sim-out/isa-hex)
//   ISA_PREFIX     测试名前缀 (默认 rv64ui-p-)
//   ISA_TESTS      只跑指定测试, 逗号分隔, 前缀可省略 (如 add,addi)
//   ISA_MAX_CYCLES 单个测试超时周期数 (默认 20000)
class IsaSpec extends AnyFunSpec with ChiselSim {
  implicit val p: CoreParams = CoreParams(numRobEntries = 16, numIssueEntries = 8)
  implicit val tlp: TileLinkParams = TileLinkParams()

  private val root: Path = Paths.get(sys.env.getOrElse("MILL_WORKSPACE_ROOT", sys.props("user.dir")))
  private val isaDir: Path = sys.env.get("ISA_DIR").map(Paths.get(_)).getOrElse(root.resolve("sim-out/isa-hex"))
  private val prefix = sys.env.getOrElse("ISA_PREFIX", "rv64ui-p-")
  private val maxCycles = sys.env.getOrElse("ISA_MAX_CYCLES", "20000").toInt
  private val skip = Set("rv64ui-p-ma_data") // 阶段一不做非对齐访存
  private val minClearWords = 4096            // 每个测试加载时至少清零 32KB
  private val resultFile: Path =
    sys.env.get("ISA_RESULT").map(Paths.get(_)).getOrElse(root.resolve("sim-out/isa-result.txt"))

  // 每个测试结束后立即追加一行, 仿真中途崩溃也能保留已完成的结果
  private def appendResult(line: String): Unit =
    Files.write(resultFile, (line + "\n").getBytes("UTF-8"), CREATE, APPEND)

  private val tests: Seq[String] = sys.env.get("ISA_TESTS") match {
    case Some(s) =>
      s.split(",").map(_.trim).filter(_.nonEmpty).map(n => if (n.startsWith(prefix)) n else prefix + n).toSeq
    case None =>
      Option(isaDir.toFile.listFiles()).toSeq.flatten
        .map(_.getName).filter(f => f.startsWith(prefix) && f.endsWith(".hex"))
        .map(_.stripSuffix(".hex")).filterNot(skip).sorted
  }

  private def readHex(path: Path): Array[BigInt] = {
    val lines = Files.readAllLines(path)
    val out = new Array[BigInt](lines.size)
    for (i <- 0 until lines.size) out(i) = BigInt(lines.get(i).trim, 16)
    out
  }

  describe("Baby R10k riscv-tests") {
    it(s"runs ${prefix}* in one simulation") {
      assert(tests.nonEmpty, s"no tests found in $isaDir, run scripts/build_isa_hex.sh first")
      val failures = ArrayBuffer[String]()
      Files.createDirectories(resultFile.getParent)
      Files.write(resultFile, Array.emptyByteArray, CREATE, TRUNCATE_EXISTING)  // 清空上一次的结果

      simulate(new TestHarness("")) { dut =>
        var clearWords = minClearWords

        for (t <- tests) {
          val words  = readHex(isaDir.resolve(t + ".hex"))
          val tohost = BigInt(Files.readString(isaDir.resolve(t + ".tohost")).trim, 16)

          // 1. 复位核, 加载程序 (复位期间 LSU 不会写内存)
          dut.io.soft_reset.poke(true.B)
          dut.io.load_valid.poke(false.B)
          dut.clock.step(2)

          val n = math.max(words.length, clearWords)
          clearWords = n
          dut.io.load_valid.poke(true.B)
          for (i <- 0 until n) {
            dut.io.load_addr.poke(i.U(17.W))
            dut.io.load_data.poke((if (i < words.length) words(i) else BigInt(0)).U(64.W))
            dut.clock.step()
          }
          dut.io.load_valid.poke(false.B)
          dut.io.tohost_addr.poke(tohost.U(64.W))

          // 2. 放开复位并运行, 直到 tohost 写入或超时
          dut.io.soft_reset.poke(false.B)
          var cycles = 0
          while (!dut.io.halt.peek().litToBoolean && cycles < maxCycles) {
            dut.clock.step()
            cycles += 1
          }

          // 3. 判定
          val halted = dut.io.halt.peek().litToBoolean
          val data   = dut.io.tohost_data.peek().litValue
          if (!halted) {
            failures += t
            appendResult(f"FAIL $t%-28s cycles=$cycles%-6d timeout")
            println(f"[FAIL] $t%-28s timeout after $cycles cycles")
          } else if (data != 1) {
            failures += t
            appendResult(f"FAIL $t%-28s cycles=$cycles%-6d tohost=0x$data%x TESTNUM=${data >> 1}")
            println(f"[FAIL] $t%-28s tohost=0x$data%x  TESTNUM=${data >> 1}  cycles=$cycles")
          } else {
            appendResult(f"PASS $t%-28s cycles=$cycles%-6d")
            println(f"[PASS] $t%-28s cycles=$cycles")
          }
        }
      }

      val summary = s"==== ${tests.length - failures.length}/${tests.length} passed ===="
      appendResult(summary)
      println(summary)
      println(s"results written to $resultFile")
      assert(failures.isEmpty, s"failed: ${failures.mkString(", ")}")
    }
  }
}
