package ogremagi

import spinal.core._
import vexiiriscv.ParamSimple

import java.io.File
import java.security.MessageDigest
import scala.collection.mutable.ArrayBuffer

object ArchMode extends Enumeration {
  type Mode = Value
  val AsymDual   = Value("asym_dual")    // Big (large L1) + Little (small L1) + Shared Coherent L2
  val SingleBig  = Value("single_big")   // Single Big core + L2 baseline
  val SymDualBig = Value("sym_dual_big") // Symmetric Dual-Big + Shared Coherent L2 baseline
}

class OgreMagiParam {
  var configName: String         = "default"
  var configFile: Option[File]   = Option.empty[File]
  var dumpConfigFile: Option[File] = Option.empty[File]

  var arch: ArchMode.Mode = ArchMode.AsymDual
  var systemFrequency     = 100 MHz
  var sharedRamBytes      = 512 KiB
  var l2Bytes             = 128 KiB // Set 0 to fall back to directory-only HubFiber
  var l2Ways              = 4
  var ramElf              = Option.empty[File]
  var withDebug           = false
  var withSimHost         = false   // Simulation-only 0x1000_0000 PeripheralEmulator SlaveBus
  var withExtMem          = false   // Export mBus as SlaveBus for SpinalSim MemoryAgent
  var memReadyFactor      = 1.0f

  // Reserved DSE configuration slots (upcoming physical isolation & custom accelerators)
  var littlePrivSramEnable = false
  var littlePrivSramBase   = 0x40000000L
  var littlePrivSramBytes  = 32 KiB
  var bigAccelType         = "none"
  var bigAccelLanes        = 0
  var bigAccelWeightBits   = 4
  var littleAccelType      = "none"
  var littleAccelLanes     = 0

  // Big core (System 2 / Brain): dual-issue, large L1I/L1D (16 KiB / 16 KiB), TL-C coherent
  val bigCore = new ParamSimple()
  // Little core (System 1 / Cerebellum): lean single-issue, small L1I/L1D (4 KiB / 4 KiB), TL-C coherent
  val littleCore = new ParamSimple()

  // Deferred CLI overrides so --config is always loaded first regardless of argument order
  private val cliOverrides = ArrayBuffer[() => Unit]()

  def applyDefaultCoreConfigs(): Unit = {
    // Big core: dual-issue + BTB/GShare/RAS + LateALU + 16 KiB L1I + 16 KiB L1D
    bigCore.xlen                 = 32
    bigCore.addISA("m", "a", "c")
    bigCore.decoders             = 2
    bigCore.lanes                = 2
    bigCore.allowBypassFrom      = 0
    bigCore.withLateAlu          = true
    bigCore.withBtb              = true
    bigCore.withGShare           = true
    bigCore.withRas              = true
    bigCore.withAlignerBuffer    = true
    bigCore.withDispatcherBuffer = true
    bigCore.fetchForkAt          = 1
    bigCore.lsuPmaAt             = 1
    bigCore.lsuForkAt            = 1
    bigCore.relaxedBranch        = true
    bigCore.resetVector          = 0x80000000L

    bigCore.fetchL1Enable        = true
    bigCore.fetchL1Sets          = 64
    bigCore.fetchL1Ways          = 4
    bigCore.fetchL1ReducedBank   = true
    bigCore.fetchL1RefillCount   = 2
    bigCore.fetchL1Prefetch      = "nl"
    bigCore.fetchMemDataWidthMin = 64

    bigCore.lsuL1Enable          = true
    bigCore.lsuL1Sets            = 64
    bigCore.lsuL1Ways            = 4
    bigCore.lsuL1RefillCount     = 4
    bigCore.lsuL1WritebackCount  = 4
    bigCore.lsuL1Coherency       = true
    bigCore.lsuMemDataWidthMin   = 64
    bigCore.withLsuBypass        = true

    // Little core: lean single-issue + 4 KiB L1I + 4 KiB L1D (coherent TL-C)
    littleCore.xlen                 = 32
    littleCore.addISA("m", "a", "c")
    littleCore.decoders             = 1
    littleCore.lanes                = 1
    littleCore.allowBypassFrom      = 0
    littleCore.fetchForkAt          = 1
    littleCore.lsuPmaAt             = 1
    littleCore.lsuForkAt            = 1
    littleCore.relaxedBranch        = true
    littleCore.resetVector          = 0x80000000L

    littleCore.fetchL1Enable        = true
    littleCore.fetchL1Sets          = 32
    littleCore.fetchL1Ways          = 2
    littleCore.fetchL1RefillCount   = 1
    littleCore.fetchMemDataWidthMin = 64

    littleCore.lsuL1Enable          = true
    littleCore.lsuL1Sets            = 32
    littleCore.lsuL1Ways            = 2
    littleCore.lsuL1RefillCount     = 2
    littleCore.lsuL1WritebackCount  = 2
    littleCore.lsuL1Coherency       = true
    littleCore.lsuMemDataWidthMin   = 64
    littleCore.withLsuBypass        = true
  }

  applyDefaultCoreConfigs()
  legalize()

  def addOptions(parser: scopt.OptionParser[Unit]): Unit = {
    import parser._
    opt[String]("config")
      .text("Path to YAML or JSON SoC configuration file (loaded before CLI overrides)")
      .action { (v, _) => configFile = Some(new File(v)) }
    opt[String]("dump-config")
      .text("Write resolved hardware configuration JSON snapshot to path")
      .action { (v, _) => dumpConfigFile = Some(new File(v)) }
    opt[String]("arch")
      .text("SoC architecture variant: asym_dual | single_big | sym_dual_big")
      .action { (v, _) => cliOverrides += (() => arch = ArchMode.withName(v)) }
    opt[Int]("shared-ram-kb")
      .text("Main shared SRAM size in KiB (default: 512)")
      .action { (v, _) => cliOverrides += (() => sharedRamBytes = v KiB) }
    opt[Int]("l2-kb")
      .text("Shared coherent L2 cache size in KiB; 0 uses HubFiber without L2 data array (default: 128)")
      .action { (v, _) => cliOverrides += (() => l2Bytes = v KiB) }
    opt[Int]("l2-ways")
      .text("Shared coherent L2 associativity ways (default: 4)")
      .action { (v, _) => cliOverrides += (() => l2Ways = v) }
    opt[String]("ram-elf")
      .text("Optional ELF file to preload into main shared SRAM")
      .action { (v, _) => cliOverrides += (() => ramElf = Some(new File(v))) }
    opt[Boolean]("with-debug")
      .text("Enable RISC-V Debug Module")
      .action { (v, _) => cliOverrides += (() => withDebug = v) }
    opt[Boolean]("with-sim-host")
      .text("Expose simulation-only 0x1000_0000 PeripheralEmulator bus (default: false)")
      .action { (v, _) => cliOverrides += (() => withSimHost = v) }
    opt[Boolean]("ext-mem")
      .text("Expose mBus as external SlaveBus instead of on-chip RamFiber (default: false)")
      .action { (v, _) => cliOverrides += (() => withExtMem = v) }
  }

  def legalize(): Unit = {
    configFile.foreach { f =>
      OgreMagiConfigLoader.loadInto(f, this)
      configFile = None // Prevent double-loading if legalize() is called more than once
    }
    cliOverrides.foreach(_())
    cliOverrides.clear()

    bigCore.privParam.withDebug    = withDebug
    littleCore.privParam.withDebug = withDebug
    bigCore.fixIsaParams()
    littleCore.fixIsaParams()

    dumpConfigFile.foreach(OgreMagiConfigLoader.dumpResolvedJson(this, _))
  }

  /** Short deterministic hash of all RTL-affecting parameters (for Verilator workspace reuse). */
  def rtlFingerprint(): String = {
    val raw = Seq(
      arch.toString,
      sharedRamBytes.toString,
      l2Bytes.toString,
      l2Ways.toString,
      withDebug.toString,
      withSimHost.toString,
      withExtMem.toString,
      bigCore.getName(),
      littleCore.getName()
    ).mkString("|")
    val md = MessageDigest.getInstance("SHA-256")
    md.digest(raw.getBytes("UTF-8")).take(5).map(b => f"${b & 0xff}%02x").mkString
  }
}
