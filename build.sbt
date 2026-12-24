name := "smile"

lazy val scala213 = "2.13.18"
lazy val scala3 = "3.9.0"
lazy val supportedScalaVersions = List(scala213, scala3)
lazy val os = sys.props.get("os.name").get.toLowerCase.split(" ")(0)

lazy val commonSettings = Seq(
  // skip packageDoc task on stage
  Compile / packageDoc / mappings := Seq(),
  // always set scala version including Java only modules
  scalaVersion := scala3,

  description := "Statistical Machine Intelligence and Learning Engine",
  organization := "com.github.haifengl",
  organizationName := "Haifeng Li",
  organizationHomepage := Some(uri("https://www.aihalo.dev/")),
  version := "7.4.0",

  // Run in a separate JVM, to make sure sbt waits until all threads have
  // finished before returning.
  // If you want to keep the application running while executing other
  // sbt tasks, consider https://github.com/spray/sbt-revolver/
  Test / fork := true,

  autoAPIMappings := true,
  Test / baseDirectory := (ThisBuild/Test/run/baseDirectory).value,
  Test / parallelExecution := false,
  Test / publishArtifact := false,
  Test / javaOptions ++= Seq(
    "-XX:+UseZGC",
    "-Xss4M",
    "-XX:MaxMetaspaceSize=1024M",
    "-XX:+UseCompactObjectHeaders",
    "-XX:+UseCompressedOops",
    "-XX:ObjectAlignmentInBytes=16",
    "-XX:+UseNUMA",
    "-XX:+UseStringDeduplication",
    "--enable-native-access=ALL-UNNAMED",
    "--add-opens=java.base/java.nio=ALL-UNNAMED",
    "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
    "--add-opens=java.base/java.lang=ALL-UNNAMED",
    "--add-opens=java.base/java.lang.invoke=ALL-UNNAMED",
    "--add-opens=java.base/java.util=ALL-UNNAMED",
    "-Dorg.slf4j.simpleLogger.defaultLogLevel=debug"
  ) ++ {
    // Forward only JVM system properties set via `sbt -J-Dkey=value` into the
    // forked test JVM. Do NOT snapshot getenv() here — an sbt server keeps
    // settings from its first load and would pin stale paths into -D, which then
    // override a newer SMILE_ONNX_GENAI_MODEL in the shell. Forked tests already
    // inherit the client process environment for ONNXRUNTIME_* / SMILE_*.
    Seq(
      "onnxruntime.native.path",
      "onnxruntime-genai.native.path",
      "smile.onnx.genai.model",
      "smile.linalg.backend"
    ).flatMap { key =>
      sys.props.get(key).filter(_.nonEmpty).map(v => s"-D$key=$v")
    }
  },
  Test / envVars ++= {
    val binDir = s"${(Test / baseDirectory).value}/studio/src/universal/bin"
    val torchDir = s"${(Test / baseDirectory).value}/deep/libtorch/lib"
    // Prefer -J-D dirs for PATH; otherwise inherit ONNXRUNTIME_* from the fork env.
    val ortDir = sys.props.getOrElse("onnxruntime.native.path", "")
    val genaiDir = sys.props.getOrElse("onnxruntime-genai.native.path", "")
    val prefix = Seq(binDir, torchDir, ortDir, genaiDir).filter(_.nonEmpty)
    Map(os match {
      case "windows" =>
        "PATH" -> s"${prefix.mkString(";")};${System.getenv("PATH")}"
      case "mac" =>
        "DYLD_LIBRARY_PATH" -> s"${prefix.mkString(":")}:/opt/homebrew/lib/:/usr/local/lib:${System.getenv("DYLD_LIBRARY_PATH")}"
      case _ =>
        "LD_LIBRARY_PATH" -> s"${prefix.mkString(":")}:${System.getenv("LD_LIBRARY_PATH")}"
    })
  },

  versionScheme := Some("early-semver"),
  publishTo := {
    val centralSnapshots = "https://central.sonatype.com/repository/maven-snapshots/"
    if (isSnapshot.value) Some("central-snapshots" at centralSnapshots)
    else localStaging.value
  },
  publishMavenStyle := true,
  pomIncludeRepository := { _ => false },
  homepage := Some(uri("https://www.aihalo.dev/")),
  scmInfo := Some(
    ScmInfo(
      uri("https://github.com/haifengl/smile"),
      "scm:git:git@github.com:haifengl/smile.git"
    )
  ),
  developers := List(
    Developer(
      id = "haifengl",
      name = "Haifeng Li",
      email = "",
      url = uri("https://www.aihalo.dev/")
    ),
    Developer(
      id = "kklioss",
      name = "Karl Li",
      email = "",
      url = uri("https://github.com/kklioss")
    )
  ),
  licenses := List(
    "GPL-3.0-or-later" -> uri("https://www.gnu.org/licenses/gpl-3.0.html"),
    "LicenseRef-SMILE-Commercial" -> uri("https://www.aihalo.dev/licensing.html")
  ),
  Compile / packageBin / mappings += {
    val rootDir = (LocalRootProject / baseDirectory).value
    val moduleLicense = baseDirectory.value / "LICENSE"
    val license = if (moduleLicense.exists()) moduleLicense else rootDir / "LICENSE"
    fileConverter.value.toVirtualFile(license.toPath) -> "META-INF/LICENSE"
  }
)

lazy val javaSettings = commonSettings ++ Seq(
  crossPaths := false,
  autoScalaLibrary := false,
  Compile / compile / javacOptions ++= Seq(
    "-encoding", "UTF8",
    "-g:lines,vars,source",
    "-Xlint:deprecation",
    "-Xlint:unchecked",
    "-parameters", // for Gemini AFC
    "-source", "25",
    "-target", "25",
    "--enable-preview"
  ),
  Compile / doc / javacOptions ++= Seq(
    //"-Xdoclint:none",
    "--allow-script-in-comments",
    "-doctitle", """SMILE &mdash; Statistical Machine Intelligence &amp; Learning Engine""",
    "--add-script", "project/gtag.js",
    "-bottom", """Copyright &copy; 2010-2026 Haifeng Li. All rights reserved.
                 |Use is subject to <a href="https://raw.githubusercontent.com/haifengl/smile/master/LICENSE">license terms.</a>
                 |<script async src="https://www.googletagmanager.com/gtag/js?id=G-57GD08QCML"></script>""".stripMargin
  ),
  libraryDependencies ++= Seq(
    "org.slf4j" % "slf4j-api" % "2.0.20",
    "org.slf4j" % "slf4j-simple" % "2.0.20" % Test,
    "org.junit.jupiter" % "junit-jupiter" % "6.1.3" % Test,
    "com.github.sbt.junit" % "jupiter-interface" % JupiterKeys.jupiterVersion.value % Test
  )
)

lazy val scalaSettings = commonSettings ++ Seq(
  crossPaths := true,
  autoScalaLibrary := true,
  crossScalaVersions := supportedScalaVersions,
  scalacOptions := Seq(
    "-unchecked",
    "-deprecation",
    "-feature",
    "-encoding", "utf8",
    "-release:25"
  ),
  scalacOptions ++= {
    val scalaV = scalaVersion.value
    if (scalaV.startsWith("2.13"))
      Seq("-Xsource:3")
    else if (scalaV.startsWith("3"))
      Seq("-no-indent")
    else Seq.empty
  },
  Compile / doc / scalacOptions ++= Seq(
    "-groups",
    "-dynamic-side-menu",
    "-project-version", version.value,
    "-project-logo", "studio/src/main/resources/smile/studio/images/smile.png",
    "-project-footer", """Copyright © 2010-2026 Haifeng Li. All rights reserved.
                         |Use is subject to license terms.""".stripMargin
  ),
  libraryDependencies ++= Seq(
    "com.typesafe.scala-logging" %% "scala-logging" % "4.0.0",
    "org.scalatest" %% "scalatest" % "3.2.20" % Test,
    "org.slf4j" % "slf4j-simple" % "2.0.20" % Test
  ),
)

JavaUnidoc / unidoc / javacOptions ++= Seq(
  "-Xdoclint:none",
  "--allow-script-in-comments",
  "-doctitle", """SMILE &mdash; Statistical Machine Intelligence &amp; Learning Engine""",
  "--add-script", "project/gtag.js",
  "-bottom", """Copyright &copy; 2010-2026 Haifeng Li. All rights reserved.
               |Use is subject to <a href="https://raw.githubusercontent.com/haifengl/smile/master/LICENSE">license terms.</a>
               |<script async src="https://www.googletagmanager.com/gtag/js?id=G-57GD08QCML"></script>""".stripMargin
)

// Prevent lintUnused from reporting keys that are intentionally defined
Global / excludeLintKeys ++= Set(
  JavaUnidoc / unidoc / javacOptions,
  Debian / executableScriptName,
  Debian / sourceDirectory,
  Rpm / daemonStdoutLogFile,
  Rpm / executableScriptName,
  Rpm / name,
  Rpm / sourceDirectory,
  Universal / executableScriptName,
  UniversalDocs / name,
  UniversalSrc / name,
  rpmScriptsDirectory
)

lazy val root = project.in(file("."))
  .settings(commonSettings*)
  .enablePlugins(JavaUnidocPlugin)
  .settings(publish / skip := true)
  .settings(crossScalaVersions := Nil)
  .settings(
    (JavaUnidoc / unidoc / unidocProjectFilter) := inAnyProject -- inProjects(json, scalaModule, kotlinModule, studio)
  )
  .aggregate(core, base, nlp, deep, yolo, plot, json, scalaModule, spark, kotlinModule, studio)

lazy val base = project.in(file("base"))
  .settings(javaSettings*)

lazy val core = project.in(file("core"))
  .settings(javaSettings*)
  .dependsOn(base % "provided->provided;compile->compile;test->test;runtime->runtime")

lazy val deep = project.in(file("deep"))
  .settings(javaSettings*)
  .dependsOn(base)

// AGPL-3.0 only (see yolo/LICENSE). Modules that are not AGPL, such as studio,
// must not depend on it.
lazy val yolo = project.in(file("yolo"))
  .settings(javaSettings*)
  .settings(
    licenses := List(
      "AGPL-3.0-or-later" -> uri("https://www.gnu.org/licenses/agpl-3.0.html")
    )
  )
  .dependsOn(deep)

lazy val nlp = project.in(file("nlp"))
  .settings(javaSettings*)
  .dependsOn(core)

lazy val plot = project.in(file("plot"))
  .settings(javaSettings*)
  .dependsOn(base)

lazy val json = project.in(file("json"))
  .settings(scalaSettings*)

// Avoid naming this val `scala`: sbt 2.1.2+ wraps build.sbt expressions with
// `@scala.annotation.nowarn(...)`, which a `val scala` shadows. Keep the project id `"scala"`.
lazy val scalaModule = Project("scala", file("scala"))
  .settings(scalaSettings*)
  .dependsOn(base % "provided->provided;compile->compile;test->test;runtime->runtime")
  .dependsOn(core, nlp, plot, json)

lazy val spark = project.in(file("spark"))
  .settings(javaSettings*)
  .settings(
    Test / javaOptions += "-Dorg.slf4j.simpleLogger.defaultLogLevel=warn"
  )
  .dependsOn(core)

// Avoid naming this val `kotlin` so it does not shadow the top-level `kotlin` package
// brought in by sbt-kotlin-plugin; keep the project id `"kotlin"`.
lazy val kotlinModule = Project("kotlin", file("kotlin"))
  .settings(javaSettings*)
  .dependsOn(base % "provided->provided;compile->compile;test->test;runtime->runtime")
  .dependsOn(core, nlp, plot)

lazy val studio = project.in(file("studio"))
  .settings(javaSettings*)
  .settings(
    publish / skip := true,
    licenses := List(
      "BUSL-1.1" -> uri("https://raw.githubusercontent.com/haifengl/smile/master/studio/LICENSE"),
      "LicenseRef-SMILE-Commercial" -> uri("https://www.aihalo.dev/licensing.html")
    )
  )
  .dependsOn(deep, scalaModule, kotlinModule)
