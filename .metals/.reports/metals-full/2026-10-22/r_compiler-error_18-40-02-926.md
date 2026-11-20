error id: C7A5987FB62EC88479BAD1A592400AC2
file://<WORKSPACE>/src/main/scala/CPU/Elaborate.scala
### java.lang.AssertionError: assertion failed: file://<WORKSPACE>/src/main/scala/CPU/Elaborate.scala: 659 >= 659

occurred in the presentation compiler.



action parameters:
offset: 659
uri: file://<WORKSPACE>/src/main/scala/CPU/Elaborate.scala
text:
```scala
package MyCPU

import chisel3._
import circt.stage.ChiselStage
import MyCPU.common._

object Elaborate extends App {
    println("🚀 正在将 Baby R10k 编译为 SystemVerilog...")
    implicit val p = CoreParams(
    xLen = 64,
    numLRegs = 32,
    numPRegs = 64,
    numRobEntries = 16,
    numIssueEntries = 8,
    fetchWidth = 2,
    decodeWidth = 2
  )
  ChiselStage.emitSystemVerilogFile(
    new MyCoreTop,
    firtoolOpts = Array(
      "-disable-all-randomization", // 去掉 Chisel 自动生成的随机初始化噪声代码
      "-strip-debug-info",          // 去掉多余的调试信息，让代码更干净
      "-o", "BabyR10k_Core.sv"      // 指定输出文件名
    )
  )

  println("✅ 编译完成！请在项目根目录下查看 BabyR10k_Core.sv")

}
@@
```


presentation compiler configuration:
Scala version: 2.13.18
Classpath:
<HOME>/.cache/coursier/v1/https/repo1.maven.org/maven2/org/scala-lang/scala-library/2.13.18/scala-library-2.13.18.jar [exists ]
Options:
-Yresolve-term-conflict:package




#### Error stacktrace:

```
scala.reflect.internal.util.SourceFile.position(SourceFile.scala:34)
	scala.tools.nsc.CompilationUnits$CompilationUnit.position(CompilationUnits.scala:136)
	scala.meta.internal.pc.WithCompilationUnit.<init>(WithCompilationUnit.scala:22)
	scala.meta.internal.pc.WithSymbolSearchCollector.<init>(PcCollector.scala:358)
	scala.meta.internal.pc.PcDocumentHighlightProvider.<init>(PcDocumentHighlightProvider.scala:12)
	scala.meta.internal.pc.ScalaPresentationCompiler.$anonfun$documentHighlight$1(ScalaPresentationCompiler.scala:697)
	scala.meta.internal.pc.CompilerAccess.retryWithCleanCompiler(CompilerAccess.scala:190)
	scala.meta.internal.pc.CompilerAccess.$anonfun$withSharedCompiler$1(CompilerAccess.scala:160)
	scala.Option.map(Option.scala:242)
	scala.meta.internal.pc.CompilerAccess.withSharedCompiler(CompilerAccess.scala:159)
	scala.meta.internal.pc.CompilerAccess.$anonfun$withInterruptableCompiler$1(CompilerAccess.scala:95)
	scala.meta.internal.pc.CompilerAccess.$anonfun$onCompilerJobQueue$1(CompilerAccess.scala:221)
	scala.meta.internal.pc.CompilerJobQueue$Job.run(CompilerJobQueue.scala:157)
	java.base/java.util.concurrent.ThreadPoolExecutor.runWorker(ThreadPoolExecutor.java:1136)
	java.base/java.util.concurrent.ThreadPoolExecutor$Worker.run(ThreadPoolExecutor.java:635)
	java.base/java.lang.Thread.run(Thread.java:840)
```
#### Short summary:

java.lang.AssertionError: assertion failed: file://<WORKSPACE>/src/main/scala/CPU/Elaborate.scala: 659 >= 659