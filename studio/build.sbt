name := "smile-studio"

val ioaVersion = "1.1.0"

resolvers += Resolver.mavenLocal
resolvers += "halo-maven" at "https://maven.aihalo.dev/releases"
resolvers += "jitpack" at "https://jitpack.io"

Compile / mainClass := Some("smile.Main")

// native packager
enablePlugins(JavaAppPackaging)
maintainer := "Haifeng Li <haifeng.hli@gmail.com>"
packageName := "smile"
packageSummary := "Statistical Machine Intelligence and Learning Engine"
packageDescription :=
  """
    |SMILE is a comprehensive, high-performance machine learning framework
    |for the JVM. SMILE Studio is an agentic IDE for data science.
    |""".stripMargin

// sbt-native-packager 1.12.0 moved the file-ref helpers (toFileRef,
// toFileRefsMapping, ...) out of com.typesafe.sbt.packager.PluginCompat into
// sbtcompat.PluginCompat, provided by the sbt2-compat dependency. The new
// signatures take the FileConverter as an implicit/using parameter, which the
// `implicit val converter` below supplies.
import sbtcompat.PluginCompat
import com.typesafe.sbt.packager.MappingsHelper.*

Universal / mappings ++= {
  implicit val converter: FileConverter = fileConverter.value
  val rootDir = (LocalRootProject / baseDirectory).value

  // 1. Convert specific files using PluginCompat.toFileRef
  val rootFiles = Seq(
    (rootDir / "studio" / "README.md") -> "README.md",
    (rootDir / "studio" / "CLI.md") -> "CLI.md",
    (rootDir / "studio" / "LICENSE") -> "LICENSE.studio",
    (rootDir / "serve" / "LICENSE") -> "serve/LICENSE",
    (rootDir / "COPYING") -> "COPYING",
    (rootDir / "LICENSE") -> "LICENSE"
  ).map { case (file, target) =>
    PluginCompat.toFileRef(file) -> target
  }

  // 2. Bundle the JetBrains Runtime (JBR) that the Windows launcher runs via
  // `set JAVA_HOME=%APP_HOME%\jbr`. It must be copied whole: a partial JBR still
  // starts, because java.exe only needs lib/jvm.cfg, but then fails at first use
  // on lib/tzdb.dat and lib/tzmappings ("can't open .../tzmappings"). The
  // directory is a gitignored release input, like the bundled JBR under
  // studio/src/universal, not something this build produces.
  val jbrDir = rootDir / "studio" / "src" / "universal" / "jbr"
  val jbrMappings = PluginCompat.toFileRefsMapping(directory(jbrDir))
    .map { case (fileRef, path) =>
      // Normalize native Windows backslashes to universal forward slashes
      val universalPath = path.replace('\\', '/')
      // directory() includes "jbr/" in the path, strip it for clean mappings
      val cleanPath = universalPath.stripPrefix("jbr/")
      fileRef -> s"jbr/$cleanPath"
    }

  // 3. Filter and map resources using PluginCompat.toFileRefsMapping
  val dataDir = rootDir / "base" / "src" / "test" / "resources" / "data"
  val dataPrefixes = Set("mnist", "usps", "sqlite", "kylo", "weka", "libsvm", "regression", "sas", "stat", "sparse", "matrix")

  val dataMappings = PluginCompat.toFileRefsMapping(directory(dataDir))
    .map { case (fileRef, path) =>
      val universalPath = path.replace('\\', '/')
      fileRef -> universalPath.stripPrefix("data/")
    }
    .filter { case (_, cleanPath) => dataPrefixes.exists(cleanPath.startsWith) }
    .map { case (fileRef, cleanPath) => fileRef -> s"data/$cleanPath" }

  rootFiles ++ jbrMappings ++ dataMappings
}

// Purge stale JARs from stage/lib/ that are no longer in Universal / mappings.
// sbt-native-packager's Sync only removes files tracked in its streams cache,
// so cache resets, sbt upgrades, or prior unmanaged-to-managed dependency
// renames (e.g. ioa-agent-1.0.0.jar -> org.ioa.ioa-agent-1.0.0.jar) otherwise
// leave obsolete JARs on the wildcard `lib/*` classpath where they can shadow
// newer versions.
Universal / stage := {
  val stageDir = (Universal / stage).value
  val libDir = stageDir / "lib"
  if (libDir.isDirectory) {
    val expected = (Universal / mappings).value.collect {
      case (_, path) if path.replace('\\', '/').startsWith("lib/") =>
        path.replace('\\', '/').stripPrefix("lib/")
    }.toSet
    val log = streams.value.log
    Option(libDir.listFiles()).getOrElse(Array.empty[File]).foreach { f =>
      if (f.isFile && !expected.contains(f.getName)) {
        if (f.delete()) {
          log.info(s"Removed stale staged library: ${f.getName}")
        } else {
          log.warn(s"Could not remove stale staged library (in use?): ${f.getName}")
        }
      }
    }
  }
  stageDir
}

// dealing with long classpaths
scriptClasspath := Seq("*")

executableScriptName := "smile"
bashScriptConfigLocation := Some("${app_home}/../conf/smile.ini")
batScriptConfigLocation := Some("%APP_HOME%\\conf\\smile.ini")

bashScriptExtraDefines ++= Seq(
  """export SMILE_HOME=$(dirname "${app_home}")""",
  """addJava "-XX:MaxMetaspaceSize=1024M"""",
  """addJava "-Xss4M"""",
  """addJava "--add-opens=java.base/java.nio=ALL-UNNAMED"""",
  """addJava "--enable-native-access=ALL-UNNAMED"""",
  """addJava "-Dsmile.home=${SMILE_HOME}"""",
  """addJava "-Dscala.usejavacp=true"""", // for Scala REPL
  """addJava "-Dscala.repl.autoruncode=${app_home}/predef.sc"""",
  s"""export PYTHONPATH="$${PYTHONPATH}:$${app_home}/../lib/org.ioa.ioa-agent-${ioaVersion}.jar"""",
  """export PYTHONUTF8=1""",
  // Put the launcher's bin directory on PATH, as the .bat launcher does with
  // %~dp0. ScalaKernel looks up `scala-cli`, which `bin/setup` installs there,
  // so without this Scala notebooks only work on Windows.
  """export PATH="${app_home}:${PATH}"""",
  """source "$SMILE_HOME/venv/bin/activate"""",
  // Point the JVM at the venv's onnxruntime. The generated FFM bindings load
  // by bare name, which on Windows would let a stale C:\Windows\System32
  // copy win; an explicit absolute-path property makes the intended copy load
  // first. See smile.onnx.NativeLibrary.
  """ONNX_CAPI=$(ls -d "${SMILE_HOME}"/venv/lib/python*/site-packages/onnxruntime/capi 2>/dev/null | head -n 1)""",
  """if [ -n "$ONNX_CAPI" ]; then addJava "-Donnxruntime.native.path=$ONNX_CAPI"; fi""",
  """export LD_LIBRARY_PATH=${app_home}/../venv/Lib/site-packages/torch/lib:${app_home}/../venv/Lib/site-packages/onnxruntime/capi:$LD_LIBRARY_PATH"""
)

batScriptExtraDefines ++= Seq(
  """call :add_java -XX:MaxMetaspaceSize=1024M""",
  """call :add_java -Xss4M""",
  """call :add_java --add-opens=java.base/java.nio=ALL-UNNAMED""",
  """call :add_java --enable-native-access=ALL-UNNAMED""",
  """call :add_java --enable-preview""",
  """call :add_java -Dsmile.home=%APP_HOME%""",
  """call :add_java -Dscala.usejavacp=true""",
  """call :add_java -Dscala.repl.autoruncode=%APP_HOME%\bin\predef.sc""",
  """set "JAVA_HOME=%APP_HOME%\jbr"""",
  """set OPENBLAS_NO_AVX512=1""",
  """set OPENBLAS_NUM_THREAD=1""",
  s"""set PYTHONPATH=%PYTHONPATH%;%APP_HOME%\\lib\\org.ioa.ioa-agent-${ioaVersion}.jar""",
  """set PYTHONUTF8=1""",
  """CALL "%APP_HOME%\venv\Scripts\activate.bat"""",
  // activate.bat will set PATH with %PATH%, which is processed during parsing
  // and thus does not include the new entries. We need to set PATH afterward
  // to make sure the new entries are included.
  """set "PATH=%~dp0;%APP_HOME%\venv\Lib\site-packages\torch\lib;!PATH!"""",
  // Point the JVM at the venv's onnxruntime. Without this, the FFM bindings
  // load by bare name and a stale C:\Windows\System32\onnxruntime.dll wins the
  // DLL search order over the pip-installed copy. See smile.onnx.NativeLibrary.
  """if exist "%APP_HOME%\venv\Lib\site-packages\onnxruntime\capi" call :add_java "-Donnxruntime.native.path=%APP_HOME%\venv\Lib\site-packages\onnxruntime\capi""""
)

libraryDependencies ++= Seq(
  "org.scala-lang"   %% "scala3-repl"        % scalaVersion.value,
  "info.picocli"      % "picocli"            % "4.7.7",
  "ch.qos.logback"    % "logback-classic"    % "1.6.8",
  "org.commonmark"    % "commonmark"         % "0.33.0",
  "org.commonmark"    % "commonmark-ext-gfm-tables" % "0.33.0",
  "org.commonmark"    % "commonmark-ext-gfm-strikethrough" % "0.33.0",
  "org.commonmark"    % "commonmark-ext-autolink" % "0.33.0",
  "org.xhtmlrenderer" % "flying-saucer-core" % "10.9.0",
  "org.eclipse.lsp4j" % "org.eclipse.lsp4j"  % "1.0.0",
  "com.fifesoft"      % "rsyntaxtextarea"    % "4.1.0",
  "com.fifesoft"      % "rstaui"             % "4.0.0",
  "com.fifesoft"      % "spellchecker"       % "4.0.0",
  "com.formdev"       % "flatlaf"            % "3.8",
  "com.formdev"       % "flatlaf-fonts-jetbrains-mono" % "2.304",
  "org.apache.maven"  % "maven-resolver-provider" % "3.10.3",
  "org.apache.maven.resolver"   % "maven-resolver-supplier-mvn4" % "2.0.27",
  "photos.sluice"               % "secret-store" % "1.0.1",
  ("org.ioa"                    % "ioa-agent"    % ioaVersion).excludeAll(ExclusionRule(organization = "com.github.haifengl")),
  "com.github.haifengl"         % "smile-license" % version.value
)

// Kotlin scripting host, required at runtime by KotlinKernel. The kotlin
// module compiles against these as Provided; the host supplies them.
// Keep in sync with the `kotlin` version in gradle/libs.versions.toml.
libraryDependencies ++= {
  val kotlinV = "2.4.21"
  Seq(
    "org.jetbrains.kotlin" % "kotlin-scripting-jvm-host"    % kotlinV,
    "org.jetbrains.kotlin" % "kotlin-scripting-common"      % kotlinV,
    "org.jetbrains.kotlin" % "kotlin-scripting-jvm"         % kotlinV,
    "org.jetbrains.kotlin" % "kotlin-compiler-embeddable"   % kotlinV
  )
}

libraryDependencies ++= {
  // Keep in sync with `jackson` in gradle/libs.versions.toml.
  val jacksonV = "3.1.10"
  Seq(
    "tools.jackson.core"       % "jackson-databind"        % jacksonV,
    "tools.jackson.dataformat" % "jackson-dataformat-yaml" % jacksonV
  )
}

libraryDependencies ++= {
  val arrowV = "20.0.0"
  Seq(
    "org.duckdb"         % "duckdb_jdbc"         % "2.0.1.0",    // smile.data.SQL, used by the agents
    "org.apache.arrow"   % "arrow-dataset"       % arrowV,
    "org.apache.arrow"   % "arrow-memory-unsafe" % arrowV,
   ("org.apache.avro"    % "avro"                % "1.12.2").exclude("org.slf4j" % "slf4j-log4j12"),
    "org.xerial.snappy"  % "snappy-java"         % "1.1.10.12", // for avro
    "com.epam"           % "parso"               % "2.0.14"     // SAS7BDAT
  )
}

