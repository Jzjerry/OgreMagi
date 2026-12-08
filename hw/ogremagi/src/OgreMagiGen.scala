package ogremagi

import spinal.core._
import spinal.lib.system.tag.MemoryConnection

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
      .text("Output directory for generated Verilog and BSP headers")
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

  // Emit a lightweight C header summarizing architecture & memory map for sw/
  val headerFile = new File(outDir, "ogremagi_soc.h")
  val pw = new PrintWriter(headerFile)
  try {
    pw.println("#pragma once")
    pw.println(s"""#define OGREMAGI_ARCH "${p.arch.toString}"""")
    pw.println(f"#define OGREMAGI_SHARED_RAM_BASE 0x80000000UL")
    pw.println(f"#define OGREMAGI_SHARED_RAM_SIZE 0x${p.sharedRamBytes}%xUL")
    if (p.arch == ArchMode.AsymDual) {
      pw.println(f"#define OGREMAGI_LITTLE_PRIV_RAM_BASE 0x40000000UL")
      pw.println(f"#define OGREMAGI_LITTLE_PRIV_RAM_SIZE 0x${p.littlePrivRamBytes}%xUL")
    }
    pw.println("#define OGREMAGI_UART_BASE  0x10001000UL")
    pw.println("#define OGREMAGI_CLINT_BASE 0x10010000UL")
    pw.println("#define OGREMAGI_PLIC_BASE  0x10C00000UL")
  } finally {
    pw.close()
  }

  println(s"[OgreMagiGen] Generated RTL (${p.arch}) into: ${outDir.getAbsolutePath}")
}
