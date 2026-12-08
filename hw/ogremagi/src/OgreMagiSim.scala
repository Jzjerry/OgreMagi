package ogremagi

import rvls.spinal.{FileBackend, RvlsBackend}
import spinal.core._
import spinal.core.fiber.Fiber
import spinal.core.sim._
import spinal.lib.bus.tilelink.sim.MemoryAgent
import spinal.lib.com.uart.sim.{UartDecoder, UartEncoder}
import spinal.lib.misc.Elf
import spinal.lib.sim.SparseMemory
import vexiiriscv.test.{PeripheralEmulator, VexiiRiscvProbe}

import java.io.File
import scala.collection.mutable
import scala.collection.mutable.ArrayBuffer

/**
 * SpinalSim SoC testbench for OgreMagiSoc.
 *
 * Combines the direct-SoC simulation style of MicroSocSim with the TileLink MemoryAgent,
 * PeripheralEmulator (NaxSoftware 0x1000_0000 host portal), multi-hart VexiiRiscvProbe,
 * Konata pipeline tracing, and optional RVLS lockstep checking from SocSim / TilelinkTestBench.
 */
object OgreMagiSim extends App {
  val p = new OgreMagiParam()
  val elfs = ArrayBuffer[File]()
  val bins = ArrayBuffer[(Long, File)]()

  var traceWave          = false
  var traceKonata        = false
  var traceRvls          = false
  var withRvlsCheck      = false
  var printStats         = false
  var withStdIn          = false
  var withUart           = true
  var passSymbolName     = Option("pass")
  var failSymbolName     = Option("fail")
  var passPolicy         = "all" // "all" | "any"
  var timeoutCycles      = Option.empty[Long]
  var speedPrinterPeriod = Option.empty[Double]
  var memReadyFactorOvr  = Option.empty[Float]
  var seed               = 42
  var testName           = "test"
  var wsPath             = "../../build/soc_sim/simWorkspace"

  val sim = SimConfig
  sim.withTimeSpec(1 ns, 1 ps)

  val parser = new scopt.OptionParser[Unit]("OgreMagiSim") {
    head("OgreMagi Full-SoC SpinalSim Testbench")
    help("help").text("prints this usage text")

    opt[String]("load-elf").unbounded()
      .text("Load an ELF file into main memory (0x8000_0000); repeatable")
      .action { (v, _) => elfs += new File(v) }
    opt[Seq[String]]("load-bin").unbounded()
      .text("Load a raw binary as HEX_ADDR,FILE; repeatable")
      .action { (v, _) => bins += java.lang.Long.parseLong(v(0).replace("0x", ""), 16) -> new File(v(1)) }
    opt[String]("pass-symbol")
      .text("ELF symbol whose commit marks hart pass (default: pass; empty to disable)")
      .action { (v, _) => passSymbolName = if (v.isEmpty) None else Some(v) }
    opt[String]("fail-symbol")
      .text("ELF symbol whose commit marks simulation failure (default: fail; empty to disable)")
      .action { (v, _) => failSymbolName = if (v.isEmpty) None else Some(v) }
    opt[String]("pass-policy")
      .text("Multicore pass condition: all | any (default: all)")
      .validate(v => if (v == "all" || v == "any") success else failure("must be 'all' or 'any'"))
      .action { (v, _) => passPolicy = v }
    opt[Long]("timeout-cycles")
      .text("Fail simulation after N system clock cycles")
      .action { (v, _) => timeoutCycles = Some(v) }
    opt[Unit]("trace-wave")
      .text("Enable FST waveform dumping")
      .action { (_, _) => traceWave = true }
    opt[Unit]("trace-konata")
      .text("Enable per-hart Konata pipeline log (konata_<core>.log)")
      .action { (_, _) => traceKonata = true }
    opt[Unit]("trace-rvls")
      .text("Write RVLS tracer.log")
      .action { (_, _) => traceRvls = true }
    opt[Unit]("check-rvls")
      .text("Enable RVLS/Spike lockstep verification")
      .action { (_, _) => withRvlsCheck = true }
    opt[Unit]("print-stats")
      .text("Print per-hart VexiiRiscvProbe IPC / branch statistics on exit")
      .action { (_, _) => printStats = true }
    opt[Unit]("with-stdin")
      .text("Enable host stdin forwarding to PeripheralEmulator / UART")
      .action { (_, _) => withStdIn = true }
    opt[Boolean]("with-uart")
      .text("Attach SpinalSim UartDecoder/UartEncoder to SoC UART (default: true)")
      .action { (v, _) => withUart = v }
    opt[Double]("speed-printer")
      .text("Print simulation speed every N wall-clock seconds")
      .action { (v, _) => speedPrinterPeriod = Some(v) }
    opt[Double]("mem-ready-factor")
      .text("TileLink MemoryAgent ready probability (0..1] when --ext-mem=true (overrides config)")
      .action { (v, _) => memReadyFactorOvr = Some(v.toFloat) }
    opt[Int]("seed")
      .text("Simulation random seed (default: 42)")
      .action { (v, _) => seed = v }
    opt[String]("name")
      .text("Test run subfolder name inside workspace (default: test)")
      .action { (v, _) => testName = v }
    opt[String]("workspace")
      .text("SpinalSim workspace root path")
      .action { (v, _) => wsPath = v }

    sim.addOptions(this)
    p.addOptions(this)
  }

  assert(parser.parse(args, ()).nonEmpty, "Failed to parse OgreMagiSim arguments")

  // Enable the 0x1000_0000 simulation host portal by default in OgreMagiSim
  p.withSimHost = true
  p.legalize()

  val memReadyFactor = memReadyFactorOvr.getOrElse(p.memReadyFactor)
  val wsName = s"ogremagi_soc_${p.arch}_${p.rtlFingerprint()}"
  sim
    .withConfig(SpinalConfig(defaultConfigForClockDomains = ClockDomainConfig(resetKind = ASYNC)))
    .workspacePath(wsPath)
    .workspaceName(wsName)
    .withVerilator
  if (traceWave) {
    sim.withFstWave
  }

  class OgreMagiSocSim extends OgreMagiSoc(p) {
    Fiber patch {
      if (!p.withExtMem) {
        system.sharedRam.thread.logic.mem.simPublic()
      }
    }
  }

  println(s"[OgreMagiSim] Compiling OgreMagiSoc (name=${p.configName}, arch=${p.arch}, l2=${p.l2Bytes / 1024}KiB, extMem=${p.withExtMem}, id=${p.rtlFingerprint()})")
  val compiled = sim.compile(new OgreMagiSocSim)

  compiled.doSimUntilVoid(testName, seed = seed) { dut =>
    // 1. Clock & Reset
    dut.sysClkCd.forkStimulus()
    dut.io.asyncReset #= true
    delayed(100 ns)(dut.io.asyncReset #= false)

    speedPrinterPeriod.foreach(SimSpeedPrinter(dut.sysClkCd, _))

    // Optional cycle timeout guard
    timeoutCycles.foreach { limit =>
      fork {
        dut.sysClkCd.waitSampling(limit.toInt)
        simFailure(s"Simulation timed out after $limit cycles")
      }
    }

    // 2. UART Decoder / Encoder (115200 baud)
    if (withUart) {
      val uartBaudPeriod = hzToLong(115200 Hz)
      UartDecoder(
        uartPin = dut.system.peripheral.uart.logic.uart.txd,
        baudPeriod = uartBaudPeriod
      )
      if (withStdIn) {
        UartEncoder(
          uartPin = dut.system.peripheral.uart.logic.uart.rxd,
          baudPeriod = uartBaudPeriod
        )
      } else {
        dut.system.peripheral.uart.logic.uart.rxd #= true
      }
    } else {
      dut.system.peripheral.uart.logic.uart.rxd #= true
    }

    // 3. Resolve pass / fail symbols from loaded ELFs
    var passPc = -1L
    var failPc = -1L
    for (elfFile <- elfs) {
      require(elfFile.exists(), s"ELF file not found: ${elfFile.getAbsolutePath}")
      val elf = new Elf(elfFile, p.bigCore.xlen)
      passSymbolName.foreach { symName =>
        val sym = elf.getELFSymbol(symName)
        if (sym != null) passPc = sym.st_value
      }
      failSymbolName.foreach { symName =>
        val sym = elf.getELFSymbol(symName)
        if (sym != null) failPc = sym.st_value
      }
    }

    // 4. Per-hart VexiiRiscvProbes + optional Konata / RVLS
    val tracerFile = traceRvls.option(new FileBackend(new File(currentTestPath(), "tracer.log")))
    val rvls = withRvlsCheck.option(new RvlsBackend(new File(currentTestPath())).spinalSimFlusher(hzToLong(1000 Hz)))

    val passedHarts = mutable.Set[Int]()
    val totalHarts  = dut.system.cpus.size

    val probes = for (((tag, cpu), idx) <- dut.system.cpus.zipWithIndex) yield {
      val konata = traceKonata.option(
        new vexiiriscv.test.konata.Backend(new File(currentTestPath(), s"konata_$tag.log"))
          .spinalSimFlusher(hzToLong(1000 Hz))
      )
      val probe = new VexiiRiscvProbe(
        cpu = cpu.logic.core,
        kb = konata
      )
      probe.livenessThreshold = 50000L
      rvls.foreach(probe.add)
      tracerFile.foreach(probe.add)

      if (passPc != -1L || failPc != -1L) {
        val pcMask = if (p.bigCore.xlen == 32) 0xFFFFFFFFL else -1L
        val maskedPassPc = passPc & pcMask
        val maskedFailPc = failPc & pcMask
        probe.commitsCallbacks += { (hartId, pc) =>
          val mpc = pc & pcMask
          if (failPc != -1L && mpc == maskedFailPc) {
            delayed(1)(simFailure(s"Hart $hartId ($tag) reached fail symbol at 0x${mpc.toHexString}"))
          }
          if (passPc != -1L && mpc == maskedPassPc) {
            passedHarts += hartId
            val done = passPolicy match {
              case "any" => passedHarts.nonEmpty
              case "all" => passedHarts.size >= totalHarts
            }
            if (done) {
              delayed(1)(simSuccess())
            }
          }
        }
      }
      (tag, probe)
    }

    delayed(1)(probes.foreach(_._2.autoRegions()))

    // 5. Main Memory Initialization (On-chip RamFiber OR External MemoryAgent)
    if (p.withExtMem) {
      val mem = SparseMemory(seed = seed, randOffset = 0x80000000L)
      val ma = new MemoryAgent(
        dut.system.extMem.bus.node.bus,
        dut.resetCtrl.cd,
        seed = seed,
        randomProberFactor = 0.0f,
        memArg = Some(mem)
      )(null)
      ma.driver.driver.setFactor(memReadyFactor)

      for (elfFile <- elfs) {
        new Elf(elfFile, p.bigCore.xlen).load(mem, 0x80000000L)
        probes.foreach(_._2.backends.foreach(_.loadElf(0, elfFile)))
      }
      for ((addr, binFile) <- bins) {
        mem.loadBin(addr - 0x80000000L, binFile)
        rvls.foreach(_.loadBin(addr, binFile))
        tracerFile.foreach(_.loadBin(addr, binFile))
      }
    } else {
      for (elfFile <- elfs) {
        new Elf(elfFile, p.bigCore.xlen).load(dut.system.sharedRam.thread.logic.mem, 0x80000000L, true)
        probes.foreach(_._2.backends.foreach(_.loadElf(0, elfFile)))
      }
      for ((addr, binFile) <- bins) {
        require(addr >= 0x80000000L, s"Raw bin address 0x${addr.toHexString} below 0x80000000")
        val bytes = java.nio.file.Files.readAllBytes(binFile.toPath)
        val mem = dut.system.sharedRam.thread.logic.mem
        val wordBytes = mem.width / 8
        val baseOffset = (addr - 0x80000000L).toInt
        for (i <- bytes.indices by wordBytes) {
          var word = BigInt(0)
          for (b <- 0 until wordBytes if i + b < bytes.length) {
            word |= BigInt(bytes(i + b) & 0xff) << (b * 8)
          }
          mem.setBigInt((baseOffset + i) / wordBytes, word)
        }
        rvls.foreach(_.loadBin(addr, binFile))
        tracerFile.foreach(_.loadBin(addr, binFile))
      }
    }

    // 6. Simulation Host Portal (0x1000_0000: PUTC / PUT_HEX / PUT_DEC / STATS / FAILURE)
    val peripheral = new PeripheralEmulator(Seq.empty, Seq.empty, cd = dut.resetCtrl.cd) {
      override def getClintTime(): BigInt = probes.head._2.cycle
      val onBus = bind(dut.system.peripheral.simHost.bus.node.bus, dut.system.peripheral.simHost.bus.node.clockDomain)
    }
    peripheral.withStdIn = withStdIn

    // 7. Print per-hart probe stats on simulation end
    if (printStats) {
      onSimEnd {
        for ((tag, probe) <- probes) {
          println(s"\n=== [OgreMagiSim] Stats for core '$tag' ===")
          println(probe.getStats())
        }
      }
    }
  }
}
