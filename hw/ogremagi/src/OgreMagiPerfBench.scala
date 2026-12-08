package ogremagi

import spinal.core._
import spinal.core.sim._
import vexiiriscv.ParamSimple
import vexiiriscv.tester.{TestBench, TestOptions}

import java.io.File
import java.security.MessageDigest

/**
 * Standalone single-core performance benchmark runner for OgreMagi BigCore / LittleCore.
 *
 * Loads BigCore / LittleCore configurations from --config <yaml|json> (or OgreMagiParam defaults)
 * and runs NaxSoftware baremetal CoreMark and Dhrystone ELFs via VexiiRiscv's TestBench harness.
 */
object OgreMagiPerfBench extends App {
  var coreName   = "big"
  var benchSel   = "all"
  var configFile = Option.empty[File]
  var naxDir     = new File("../cpu/ext/NaxSoftware")
  var wsPath     = "../../build/perf/simWorkspace"
  var isaOvr     = Option.empty[String]
  var withWave   = false
  var failAfter  = 600000000L

  val parser = new scopt.OptionParser[Unit]("OgreMagiPerfBench") {
    head("OgreMagi Standalone Core Performance Benchmark (CoreMark / Dhrystone)")
    opt[String]("core")
      .text("Core under test: big | little (default: big)")
      .validate(v => if (v == "big" || v == "little") success else failure("must be 'big' or 'little'"))
      .action { (v, _) => coreName = v }
    opt[String]("bench")
      .text("Benchmark to run: coremark | dhrystone | all (default: all)")
      .validate(v => if (Set("coremark", "dhrystone", "all").contains(v)) success else failure("invalid benchmark"))
      .action { (v, _) => benchSel = v }
    opt[String]("config")
      .text("Path to YAML or JSON SoC configuration file")
      .action { (v, _) => configFile = Some(new File(v)) }
    opt[String]("nax-dir")
      .text("Path to NaxSoftware directory (default: ../cpu/ext/NaxSoftware)")
      .action { (v, _) => naxDir = new File(v) }
    opt[String]("workspace")
      .text("SpinalSim workspace root directory")
      .action { (v, _) => wsPath = v }
    opt[String]("isa")
      .text("Override NaxSoftware ISA subdirectory (e.g. rv32imac)")
      .action { (v, _) => isaOvr = Some(v) }
    opt[Unit]("with-wave")
      .text("Enable FST waveform dumping (slower)")
      .action { (_, _) => withWave = true }
    opt[Long]("fail-after")
      .text("Simulation timeout in SpinalSim time units (default: 600000000)")
      .action { (v, _) => failAfter = v }
  }

  assert(parser.parse(args, ()).nonEmpty, "Failed to parse OgreMagiPerfBench arguments")

  def resolveNaxIsa(param: ParamSimple): String = {
    val sb = new StringBuilder(s"rv${param.xlen}i")
    if (param.extension.withMul && param.extension.withDiv) {
      sb.append("ma")
    }
    if (param.extension.withRvf) sb.append("f")
    if (param.extension.withRvd) sb.append("d")
    if (param.extension.withRvc) sb.append("c")
    sb.toString()
  }

  def shortHash(s: String): String = {
    val md = MessageDigest.getInstance("SHA-256")
    md.digest(s.getBytes("UTF-8")).take(5).map(b => f"${b & 0xff}%02x").mkString
  }

  val socParam = new OgreMagiParam()
  configFile.foreach(f => socParam.configFile = Some(f))
  socParam.legalize()

  val coreParam: ParamSimple = coreName match {
    case "big"    => socParam.bigCore
    case "little" => socParam.littleCore
  }

  // Standalone NaxSoftware ELFs are linked at 0x8000_0000
  coreParam.resetVector = 0x80000000L
  coreParam.fixIsaParams()

  val isa = isaOvr.getOrElse(resolveNaxIsa(coreParam))
  val benches: Seq[(String, String)] = benchSel match {
    case "coremark"  => Seq("coremark" -> "coremark_vexii")
    case "dhrystone" => Seq("dhrystone" -> "dhrystone_vexii")
    case "all"       => Seq("coremark" -> "coremark_vexii", "dhrystone" -> "dhrystone_vexii")
  }

  val coreNameStr = coreParam.getName()
  val simConfig = SpinalSimConfig()
    .withConfig(SpinalConfig())
    .workspacePath(wsPath)
    .workspaceName(s"ogremagi_perf_${coreName}_${shortHash(coreNameStr)}")
    .withVerilator
  if (withWave) {
    simConfig.withFstWave
  }

  println(s"[OgreMagiPerfBench] Compiling core='$coreName' isa='$isa' config='$coreNameStr'")
  val compiled = simConfig.compile(TestBench.makeDut(coreParam, cpuCount = 1))

  for ((benchKey, naxName) <- benches) {
    val elfFile = new File(naxDir, s"baremetal/$naxName/build/$isa/$naxName.elf")
    require(elfFile.exists(), s"Benchmark ELF not found: ${elfFile.getAbsolutePath}")

    println(s"=== OGREMAGI_PERF_START core=$coreName bench=$benchKey isa=$isa param=$coreNameStr ===")
    System.out.flush()

    val testOpt = new TestOptions()
    testOpt.testName        = Some(s"${coreName}_${benchKey}")
    testOpt.elfs           += elfFile
    testOpt.failAfter       = Some(failAfter)
    testOpt.ibusReadyFactor = 2.0f
    testOpt.dbusReadyFactor = 2.0f
    testOpt.printStats      = true
    testOpt.withRvls        = false
    testOpt.withRvlsCheck   = false
    testOpt.withStdIn       = false
    testOpt.traceWave       = withWave

    testOpt.test(compiled)

    System.out.flush()
    println(s"=== OGREMAGI_PERF_END core=$coreName bench=$benchKey ===")
    System.out.flush()
  }
}
