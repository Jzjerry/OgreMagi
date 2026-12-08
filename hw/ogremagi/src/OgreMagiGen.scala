package ogremagi

import spinal.core._

import java.io.{File, PrintWriter}

/**
 * CLI entrypoint invoked directly via sbt or wrapped by FuseSoC generator (scripts/gen_spinal_soc.py).
 */
object OgreMagiGen extends App {
  val p = new OgreMagiParam()
  var outDir = new File("gen")

  val parser = new scopt.OptionParser[Unit]("OgreMagiGen") {
    head("OgreMagi SoC RTL Generator")
    opt[String]("out-dir")
      .text("Output directory for generated Verilog, resolved_config.json, and BSP headers")
      .action { (v, _) => outDir = new File(v) }
    p.addOptions(this)
  }

  assert(parser.parse(args, ()).nonEmpty, "Failed to parse OgreMagiGen arguments")
  p.legalize()
  outDir.mkdirs()

  val spinalConfig = SpinalConfig(
    targetDirectory = outDir.getPath,
    defaultConfigForClockDomains = ClockDomainConfig(resetKind = ASYNC)
  )

  val report = spinalConfig.generateVerilog(new OgreMagiSoc(p))

  // Emit resolved hardware configuration snapshot alongside generated RTL
  OgreMagiConfigLoader.dumpResolvedJson(p, new File(outDir, "resolved_config.json"))

  // Emit a lightweight C header summarizing architecture, cache hierarchy & memory map for sw/
  val headerFile = new File(outDir, "ogremagi_soc.h")
  val pw = new PrintWriter(headerFile)
  try {
    val bigL1iBytes    = if (p.bigCore.fetchL1Enable) p.bigCore.fetchL1Sets * p.bigCore.fetchL1Ways * 64 else 0
    val bigL1dBytes    = if (p.bigCore.lsuL1Enable) p.bigCore.lsuL1Sets * p.bigCore.lsuL1Ways * 64 else 0
    val littleL1iBytes = if (p.littleCore.fetchL1Enable) p.littleCore.fetchL1Sets * p.littleCore.fetchL1Ways * 64 else 0
    val littleL1dBytes = if (p.littleCore.lsuL1Enable) p.littleCore.lsuL1Sets * p.littleCore.lsuL1Ways * 64 else 0

    pw.println("#pragma once")
    pw.println(s"""#define OGREMAGI_CONFIG_NAME      "${p.configName}"""")
    pw.println(s"""#define OGREMAGI_ARCH             "${p.arch.toString}"""")
    pw.println(f"#define OGREMAGI_SHARED_RAM_BASE  0x80000000UL")
    pw.println(f"#define OGREMAGI_SHARED_RAM_SIZE  0x${p.sharedRamBytes}%xUL")
    pw.println(s"#define OGREMAGI_BIG_L1I_BYTES    $bigL1iBytes")
    pw.println(s"#define OGREMAGI_BIG_L1D_BYTES    $bigL1dBytes")
    pw.println(s"#define OGREMAGI_LITTLE_L1I_BYTES $littleL1iBytes")
    pw.println(s"#define OGREMAGI_LITTLE_L1D_BYTES $littleL1dBytes")
    pw.println(s"#define OGREMAGI_L2_BYTES         ${p.l2Bytes}")
    pw.println(s"#define OGREMAGI_L2_WAYS          ${p.l2Ways}")
    pw.println("#define OGREMAGI_UART_BASE        0x10001000UL")
    pw.println("#define OGREMAGI_CLINT_BASE       0x10010000UL")
    pw.println("#define OGREMAGI_PLIC_BASE        0x10C00000UL")
  } finally {
    pw.close()
  }

  println(s"[OgreMagiGen] Generated RTL (name=${p.configName}, arch=${p.arch}, L2=${p.l2Bytes / 1024}KiB, id=${p.rtlFingerprint()}) into: ${outDir.getAbsolutePath}")
}
