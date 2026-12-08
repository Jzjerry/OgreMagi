package ogremagi

import org.yaml.snakeyaml.Yaml
import spinal.core._
import vexiiriscv.ParamSimple

import java.io.{File, FileInputStream, PrintWriter}
import java.util.{List => JList, Map => JMap}
import scala.collection.JavaConverters._

/* TODO: This one seems quite dirty/redundant to me. 
          Imagine that whenever we tried to modify the SoC and components,
          we will need to modify this file as well.
          That's not very ideal.
*/

/**
 * Loads OgreMagi SoC configurations from YAML or JSON files (YAML 1.2 superset of JSON)
 * using SnakeYAML (already provided via VexiiRiscv dependencies) and emits resolved JSON snapshots.
 */
object OgreMagiConfigLoader {

  private def asMap(obj: Any, ctx: String): Map[String, Any] = obj match {
    case m: JMap[_, _] =>
      m.asScala.map { case (k, v) => k.toString -> v }.toMap
    case null => Map.empty
    case other =>
      throw new IllegalArgumentException(s"[OgreMagiConfigLoader] Expected mapping at '$ctx', got ${other.getClass.getSimpleName}")
  }

  private def asInt(obj: Any, ctx: String): Int = obj match {
    case n: Number => n.intValue()
    case s: String => Integer.decode(s).intValue()
    case other =>
      throw new IllegalArgumentException(s"[OgreMagiConfigLoader] Expected integer at '$ctx', got $other")
  }

  private def asLong(obj: Any, ctx: String): Long = obj match {
    case n: Number => n.longValue()
    case s: String => java.lang.Long.decode(s).longValue()
    case other =>
      throw new IllegalArgumentException(s"[OgreMagiConfigLoader] Expected long at '$ctx', got $other")
  }

  private def asDouble(obj: Any, ctx: String): Double = obj match {
    case n: Number => n.doubleValue()
    case s: String => s.toDouble
    case other =>
      throw new IllegalArgumentException(s"[OgreMagiConfigLoader] Expected number at '$ctx', got $other")
  }

  private def asBool(obj: Any, ctx: String): Boolean = obj match {
    case b: java.lang.Boolean => b.booleanValue()
    case s: String            => s.toBoolean
    case other =>
      throw new IllegalArgumentException(s"[OgreMagiConfigLoader] Expected boolean at '$ctx', got $other")
  }

  private def asString(obj: Any, ctx: String): String = obj match {
    case s: String => s
    case other     => other.toString
  }

  private def asStringSeq(obj: Any, ctx: String): Seq[String] = obj match {
    case l: JList[_] => l.asScala.map(_.toString).toSeq
    case other =>
      throw new IllegalArgumentException(s"[OgreMagiConfigLoader] Expected list at '$ctx', got $other")
  }

  private def checkAllowedKeys(m: Map[String, Any], allowed: Set[String], ctx: String): Unit = {
    val unknown = m.keySet.diff(allowed)
    require(unknown.isEmpty, s"[OgreMagiConfigLoader] Unknown keys in '$ctx': ${unknown.mkString(", ")}")
  }

  private def isPow2(v: Int): Boolean = v > 0 && (v & (v - 1)) == 0

  private def applyCoreConfig(coreMap: Map[String, Any], core: ParamSimple, coherency: Boolean, ctx: String): Unit = {
    checkAllowedKeys(
      coreMap,
      Set(
        "xlen", "isa", "decoders", "lanes", "allow_bypass_from", "late_alu",
        "relaxed_branch", "aligner_buffer", "dispatcher_buffer",
        "branch_pred", "fetch_l1", "lsu_l1", "accel"
      ),
      ctx
    )

    coreMap.get("xlen").foreach(v => core.xlen = asInt(v, s"$ctx.xlen"))
    coreMap.get("isa").foreach { v =>
      // Reset optional ISA flags and apply exact configured list on top of base I/Zicsr/Zifencei
      core.extension = vexiiriscv.ExtensionManager(Set("zicsr", "zifencei"))
      val exts = asStringSeq(v, s"$ctx.isa")
      if (exts.nonEmpty) core.addISA(exts: _*)
    }
    coreMap.get("decoders").foreach(v => core.decoders = asInt(v, s"$ctx.decoders"))
    coreMap.get("lanes").foreach(v => core.lanes = asInt(v, s"$ctx.lanes"))
    coreMap.get("allow_bypass_from").foreach(v => core.allowBypassFrom = asInt(v, s"$ctx.allow_bypass_from"))
    coreMap.get("late_alu").foreach(v => core.withLateAlu = asBool(v, s"$ctx.late_alu"))
    coreMap.get("relaxed_branch").foreach(v => core.relaxedBranch = asBool(v, s"$ctx.relaxed_branch"))
    coreMap.get("aligner_buffer").foreach(v => core.withAlignerBuffer = asBool(v, s"$ctx.aligner_buffer"))
    coreMap.get("dispatcher_buffer").foreach(v => core.withDispatcherBuffer = asBool(v, s"$ctx.dispatcher_buffer"))

    coreMap.get("branch_pred").foreach { raw =>
      val bp = asMap(raw, s"$ctx.branch_pred")
      checkAllowedKeys(bp, Set("btb", "btb_sets", "gshare", "ras"), s"$ctx.branch_pred")
      bp.get("btb").foreach(v => core.withBtb = asBool(v, s"$ctx.branch_pred.btb"))
      bp.get("btb_sets").foreach { v =>
        val sets = asInt(v, s"$ctx.branch_pred.btb_sets")
        require(isPow2(sets), s"$ctx.branch_pred.btb_sets must be power of 2, got $sets")
        core.btbSets = sets
      }
      bp.get("gshare").foreach(v => core.withGShare = asBool(v, s"$ctx.branch_pred.gshare"))
      bp.get("ras").foreach(v => core.withRas = asBool(v, s"$ctx.branch_pred.ras"))
    }

    coreMap.get("fetch_l1").foreach { raw =>
      val fl1 = asMap(raw, s"$ctx.fetch_l1")
      checkAllowedKeys(
        fl1,
        Set("enable", "sets", "ways", "refill_count", "prefetch", "reduced_bank", "mem_data_width_min"),
        s"$ctx.fetch_l1"
      )
      fl1.get("enable").foreach(v => core.fetchL1Enable = asBool(v, s"$ctx.fetch_l1.enable"))
      fl1.get("sets").foreach { v =>
        val s = asInt(v, s"$ctx.fetch_l1.sets")
        require(isPow2(s), s"$ctx.fetch_l1.sets must be power of 2, got $s")
        core.fetchL1Sets = s
      }
      fl1.get("ways").foreach { v =>
        val w = asInt(v, s"$ctx.fetch_l1.ways")
        require(isPow2(w), s"$ctx.fetch_l1.ways must be power of 2, got $w")
        core.fetchL1Ways = w
      }
      fl1.get("refill_count").foreach(v => core.fetchL1RefillCount = asInt(v, s"$ctx.fetch_l1.refill_count"))
      fl1.get("prefetch").foreach(v => core.fetchL1Prefetch = asString(v, s"$ctx.fetch_l1.prefetch"))
      fl1.get("reduced_bank").foreach(v => core.fetchL1ReducedBank = asBool(v, s"$ctx.fetch_l1.reduced_bank"))
      fl1.get("mem_data_width_min").foreach(v => core.fetchMemDataWidthMin = asInt(v, s"$ctx.fetch_l1.mem_data_width_min"))
    }

    coreMap.get("lsu_l1").foreach { raw =>
      val ll1 = asMap(raw, s"$ctx.lsu_l1")
      checkAllowedKeys(
        ll1,
        Set(
          "enable", "sets", "ways", "refill_count", "writeback_count",
          "store_buffer_slots", "store_buffer_ops", "hardware_prefetch",
          "bypass", "mem_data_width_min"
        ),
        s"$ctx.lsu_l1"
      )
      ll1.get("enable").foreach(v => core.lsuL1Enable = asBool(v, s"$ctx.lsu_l1.enable"))
      ll1.get("sets").foreach { v =>
        val s = asInt(v, s"$ctx.lsu_l1.sets")
        require(isPow2(s), s"$ctx.lsu_l1.sets must be power of 2, got $s")
        core.lsuL1Sets = s
      }
      ll1.get("ways").foreach { v =>
        val w = asInt(v, s"$ctx.lsu_l1.ways")
        require(isPow2(w), s"$ctx.lsu_l1.ways must be power of 2, got $w")
        core.lsuL1Ways = w
      }
      ll1.get("refill_count").foreach(v => core.lsuL1RefillCount = asInt(v, s"$ctx.lsu_l1.refill_count"))
      ll1.get("writeback_count").foreach(v => core.lsuL1WritebackCount = asInt(v, s"$ctx.lsu_l1.writeback_count"))
      ll1.get("store_buffer_slots").foreach(v => core.lsuStoreBufferSlots = asInt(v, s"$ctx.lsu_l1.store_buffer_slots"))
      ll1.get("store_buffer_ops").foreach(v => core.lsuStoreBufferOps = asInt(v, s"$ctx.lsu_l1.store_buffer_ops"))
      ll1.get("hardware_prefetch").foreach(v => core.lsuHardwarePrefetch = asString(v, s"$ctx.lsu_l1.hardware_prefetch"))
      ll1.get("bypass").foreach(v => core.withLsuBypass = asBool(v, s"$ctx.lsu_l1.bypass"))
      ll1.get("mem_data_width_min").foreach(v => core.lsuMemDataWidthMin = asInt(v, s"$ctx.lsu_l1.mem_data_width_min"))
      core.lsuL1Coherency = coherency && core.lsuL1Enable
    }

    // Hardware legality checks
    if (core.withLateAlu) {
      require(core.allowBypassFrom == 0, s"$ctx: late_alu=true requires allow_bypass_from=0")
    }
    if (core.lsuL1Coherency) {
      require(core.lsuL1WritebackCount >= 2, s"$ctx: coherent lsu_l1 requires writeback_count >= 2")
    }
  }

  def loadInto(file: File, p: OgreMagiParam): Unit = {
    require(file.exists(), s"[OgreMagiConfigLoader] Config file not found: ${file.getAbsolutePath}")
    val yaml = new Yaml()
    val fis = new FileInputStream(file)
    val rootObj = try {
      yaml.load(fis)
    } finally {
      fis.close()
    }
    val root = asMap(rootObj, "root")
    checkAllowedKeys(
      root,
      Set("schema_version", "name", "description", "system", "memory_hierarchy", "cores"),
      "root"
    )

    root.get("schema_version").foreach { v =>
      val sv = asInt(v, "schema_version")
      require(sv == 1, s"[OgreMagiConfigLoader] Unsupported schema_version=$sv (expected 1)")
    }
    root.get("name").foreach(v => p.configName = asString(v, "name"))

    // 1. system
    root.get("system").foreach { raw =>
      val sys = asMap(raw, "system")
      checkAllowedKeys(sys, Set("arch", "freq_mhz", "shared_ram_kb", "with_debug"), "system")
      sys.get("arch").foreach(v => p.arch = ArchMode.withName(asString(v, "system.arch")))
      sys.get("freq_mhz").foreach(v => p.systemFrequency = asInt(v, "system.freq_mhz") MHz)
      sys.get("shared_ram_kb").foreach(v => p.sharedRamBytes = asInt(v, "system.shared_ram_kb") KiB)
      sys.get("with_debug").foreach(v => p.withDebug = asBool(v, "system.with_debug"))
    }

    // 2. memory_hierarchy
    var coherency = true
    root.get("memory_hierarchy").foreach { raw =>
      val mh = asMap(raw, "memory_hierarchy")
      checkAllowedKeys(mh, Set("coherency", "l2", "little_priv_sram", "ext_mem"), "memory_hierarchy")
      mh.get("coherency").foreach(v => coherency = asBool(v, "memory_hierarchy.coherency"))

      mh.get("l2").foreach { l2Raw =>
        val l2 = asMap(l2Raw, "memory_hierarchy.l2")
        checkAllowedKeys(l2, Set("enable", "size_kb", "ways"), "memory_hierarchy.l2")
        val enabled = l2.get("enable").map(asBool(_, "memory_hierarchy.l2.enable")).getOrElse(true)
        if (!enabled) {
          p.l2Bytes = 0
        } else {
          l2.get("size_kb").foreach(v => p.l2Bytes = asInt(v, "memory_hierarchy.l2.size_kb") KiB)
        }
        l2.get("ways").foreach { v =>
          val w = asInt(v, "memory_hierarchy.l2.ways")
          require(isPow2(w), s"memory_hierarchy.l2.ways must be power of 2, got $w")
          p.l2Ways = w
        }
      }

      mh.get("little_priv_sram").foreach { psRaw =>
        val ps = asMap(psRaw, "memory_hierarchy.little_priv_sram")
        checkAllowedKeys(ps, Set("enable", "base_addr", "size_kb"), "memory_hierarchy.little_priv_sram")
        ps.get("enable").foreach(v => p.littlePrivSramEnable = asBool(v, "memory_hierarchy.little_priv_sram.enable"))
        ps.get("base_addr").foreach(v => p.littlePrivSramBase = asLong(v, "memory_hierarchy.little_priv_sram.base_addr"))
        ps.get("size_kb").foreach(v => p.littlePrivSramBytes = asInt(v, "memory_hierarchy.little_priv_sram.size_kb") KiB)
      }

      mh.get("ext_mem").foreach { emRaw =>
        val em = asMap(emRaw, "memory_hierarchy.ext_mem")
        checkAllowedKeys(em, Set("enable", "ready_factor"), "memory_hierarchy.ext_mem")
        em.get("enable").foreach(v => p.withExtMem = asBool(v, "memory_hierarchy.ext_mem.enable"))
        em.get("ready_factor").foreach(v => p.memReadyFactor = asDouble(v, "memory_hierarchy.ext_mem.ready_factor").toFloat)
      }
    }

    if (p.l2Bytes > 0) {
      require(coherency, "[OgreMagiConfigLoader] L2 CacheFiber requires memory_hierarchy.coherency = true")
    }

    // 3. cores
    root.get("cores").foreach { raw =>
      val cores = asMap(raw, "cores")
      checkAllowedKeys(cores, Set("big", "little"), "cores")
      cores.get("big").foreach { bRaw =>
        val bMap = asMap(bRaw, "cores.big")
        applyCoreConfig(bMap, p.bigCore, coherency, "cores.big")
        bMap.get("accel").foreach { aRaw =>
          val aMap = asMap(aRaw, "cores.big.accel")
          checkAllowedKeys(aMap, Set("type", "lanes", "weight_bits"), "cores.big.accel")
          aMap.get("type").foreach(v => p.bigAccelType = asString(v, "cores.big.accel.type"))
          aMap.get("lanes").foreach(v => p.bigAccelLanes = asInt(v, "cores.big.accel.lanes"))
          aMap.get("weight_bits").foreach(v => p.bigAccelWeightBits = asInt(v, "cores.big.accel.weight_bits"))
        }
      }
      cores.get("little").foreach { lRaw =>
        val lMap = asMap(lRaw, "cores.little")
        applyCoreConfig(lMap, p.littleCore, coherency, "cores.little")
        lMap.get("accel").foreach { aRaw =>
          val aMap = asMap(aRaw, "cores.little.accel")
          checkAllowedKeys(aMap, Set("type", "lanes", "weight_bits"), "cores.little.accel")
          aMap.get("type").foreach(v => p.littleAccelType = asString(v, "cores.little.accel.type"))
          aMap.get("lanes").foreach(v => p.littleAccelLanes = asInt(v, "cores.little.accel.lanes"))
        }
      }
    }
  }

  private def coreToJson(core: ParamSimple, accelType: String, accelLanes: Int): String = {
    val l1iBytes = if (core.fetchL1Enable) core.fetchL1Sets * core.fetchL1Ways * 64 else 0
    val l1dBytes = if (core.lsuL1Enable) core.lsuL1Sets * core.lsuL1Ways * 64 else 0
    s"""{
       |      "vexii_name": "${core.getName()}",
       |      "xlen": ${core.xlen},
       |      "decoders": ${core.decoders},
       |      "lanes": ${core.lanes},
       |      "late_alu": ${core.withLateAlu},
       |      "btb": ${core.withBtb},
       |      "btb_sets": ${core.btbSets},
       |      "gshare": ${core.withGShare},
       |      "ras": ${core.withRas},
       |      "l1i_bytes": $l1iBytes,
       |      "l1d_bytes": $l1dBytes,
       |      "l1_coherent": ${core.lsuL1Coherency},
       |      "accel_type": "$accelType",
       |      "accel_lanes": $accelLanes
       |    }""".stripMargin
  }

  def dumpResolvedJson(p: OgreMagiParam, outFile: File): Unit = {
    val parent = outFile.getParentFile
    if (parent != null) parent.mkdirs()
    val pw = new PrintWriter(outFile)
    try {
      pw.println(
        s"""{
           |  "schema_version": 1,
           |  "name": "${p.configName}",
           |  "arch": "${p.arch}",
           |  "freq_hz": ${p.systemFrequency.toLong},
           |  "shared_ram_bytes": ${p.sharedRamBytes},
           |  "l2_bytes": ${p.l2Bytes},
           |  "l2_ways": ${p.l2Ways},
           |  "little_priv_sram_enable": ${p.littlePrivSramEnable},
           |  "little_priv_sram_bytes": ${p.littlePrivSramBytes},
           |  "with_ext_mem": ${p.withExtMem},
           |  "mem_ready_factor": ${p.memReadyFactor},
           |  "cores": {
           |    "big": ${coreToJson(p.bigCore, p.bigAccelType, p.bigAccelLanes)},
           |    "little": ${coreToJson(p.littleCore, p.littleAccelType, p.littleAccelLanes)}
           |  }
           |}""".stripMargin
      )
    } finally {
      pw.close()
    }
  }
}
