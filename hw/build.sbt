val spinalVersion = "dev"
val scalaVer = "2.12.18"
val scalaBinVer = scalaVer.split("\\.").dropRight(1).mkString(".")

// Reference the VexiiRiscv submodule as an external sbt build (keeps hw/cpu 100% unmodified).
// Note: SPINALHDL_PATH should point to hw/cpu/ext/SpinalHDL (auto-set by Makefile & gen_spinal_soc.py).
lazy val vexiiriscv = ProjectRef(file("cpu"), "ret")

// OgreMagi top-level package (parallel to vexiiriscv, flat hw/ogremagi/src/ layout)
lazy val ogremagi = (project in file("ogremagi"))
  .dependsOn(vexiiriscv)
  .settings(
    name := "OgreMagi",
    scalaVersion := scalaVer,
    scalacOptions += {
      val pluginJar = (ThisBuild / baseDirectory).value /
        s"cpu/ext/SpinalHDL/idslplugin/target/scala-$scalaBinVer/spinalhdl-idsl-plugin_$scalaBinVer-$spinalVersion.jar"
      s"-Xplugin:${pluginJar.getAbsolutePath}"
    },
    scalacOptions += "-Xplugin-require:idsl-plugin",
    scalacOptions += "-language:reflectiveCalls",
    javaOptions += "-Xss16M",
    fork := true,
    Compile / scalaSource := baseDirectory.value / "src",
    Test / scalaSource := baseDirectory.value / "test"
  )

lazy val root = (project in file("."))
  .aggregate(ogremagi)
  .settings(
    name := "OgreMagiWorkspace",
    scalaVersion := scalaVer
  )
