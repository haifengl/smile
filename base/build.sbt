name := "smile-base"

packageOptions += Package.ManifestAttributes("Automatic-Module-Name" -> "smile.base")

libraryDependencies ++= {
  val arrowV = "20.0.0"
  Seq(
    // Jackson 3.1 is the LTS line and what the Quarkus 4.0.x BOM manages;
    // keep in sync with `jackson` in gradle/libs.versions.toml.
    "tools.jackson.core" % "jackson-databind" % "3.1.10",
   ("org.apache.commons" % "commons-csv" % "1.14.1").exclude("commons-codec" % "commons-codec"),
    "commons-codec"      % "commons-codec" % "1.23.0", // mitigate CVE-2026-119078
    "org.duckdb"         % "duckdb_jdbc" % "2.0.1.0" % Provided, // smile.data.SQL
    "org.apache.arrow"   % "arrow-dataset" % arrowV % Provided,
    "org.apache.arrow"   % "arrow-memory-unsafe" % arrowV % Provided,
   ("org.apache.avro"    % "avro" % "1.12.2" % Provided).exclude("org.slf4j" % "slf4j-log4j12"),
    "org.xerial.snappy"  % "snappy-java" % "1.1.10.12" % Provided, // for avro
    "com.epam"           % "parso" % "2.0.14" % Provided, // SAS7BDAT
    "org.eclipse.lsp4j"  % "org.eclipse.lsp4j" % "1.0.0" % Provided,
    "org.xerial"         % "sqlite-jdbc" % "3.55.0.0" % Test
  )
}
