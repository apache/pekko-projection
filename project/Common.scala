/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

import org.apache.pekko.projections.Dependencies
import sbtdynver.DynVerPlugin.autoImport._
import com.lightbend.paradox.projectinfo.ParadoxProjectInfoPluginKeys._
import org.mdedetrich.apache.sonatype.ApacheSonatypePlugin
import sbt.Keys._
import sbt._
import sbt.plugins.JvmPlugin
import com.typesafe.tools.mima.plugin.MimaKeys._
import sbtdynver.DynVerPlugin
import com.github.sbt.JavaFormatterPlugin.autoImport.javafmtSortImports

object Common extends AutoPlugin {

  override def trigger = allRequirements

  override def requires = JvmPlugin && ApacheSonatypePlugin && DynVerPlugin

  override def globalSettings =
    Seq(
      startYear := Some(2022),
      // apiURL defined in projectSettings because version.value is not correct here
      scmInfo := Some(
        ScmInfo(
          url("https://github.com/apache/pekko-projection"),
          "git@github.com:apache/pekko-projection.git")),
      developers += Developer(
        "contributors",
        "Contributors",
        "dev@pekko.apache.org",
        url("https://github.com/apache/pekko-projection/graphs/contributors")),
      description := "Apache Pekko Projection.",
      excludeLintKeys ++= Set(mimaPreviousArtifacts))

  val mimaCompareVersion = "1.0.0"

  override lazy val projectSettings = Seq(
    projectInfoVersion := (if (isSnapshot.value) "snapshot" else version.value),
    crossVersion := CrossVersion.binary,
    crossScalaVersions := Dependencies.PublishedScalaVersions,
    scalaVersion := Dependencies.Scala213,
    javacOptions ++= List("-Xlint:unchecked", "-Xlint:deprecation"),
    // Keep the Java 17 API baseline when the build runs on a newer JDK.
    Compile / javacOptions ++= Seq("--release", "17"),
    // Scala 3 already targets Java 17 via PekkoDisciplinePlugin.
    Compile / scalacOptions ++= {
      if (scalaBinaryVersion.value == "2.13") Seq("-release", "17") else Nil
    },
    Compile / doc / scalacOptions := scalacOptions.value ++ Seq(
      "-doc-title",
      "Apache Pekko Projection",
      "-doc-version",
      version.value,
      "-sourcepath",
      (ThisBuild / baseDirectory).value.toString,
      "-doc-source-url", {
        val branch = if (isSnapshot.value) "main" else s"v${version.value}"
        s"https://github.com/apache/pekko-projection/tree/${branch}€{FILE_PATH_EXT}#L€{FILE_LINE}"
      }) ++
    (if (scalaBinaryVersion.value.startsWith("3")) {
       Seq("-skip-packages:org.apache.pekko.pattern")
     } else {
       Seq("-skip-packages", "org.apache.pekko.pattern")
     }),
    autoAPIMappings := true,
    // SemanticDB must retain unused-import diagnostics for OrganizeImports.
    // Informational diagnostics also work when the normal build treats warnings as errors.
    scalacOptions ++= {
      if (!semanticdbEnabled.value) Nil
      else if (scalaBinaryVersion.value == "2.13")
        Seq("-Wunused:imports", "-Wconf:cat=unused-imports:i")
      else if (scalaBinaryVersion.value == "3")
        Seq("-Wunused:imports", "-Wconf:msg=unused import:i")
      else Nil
    },

    javafmtSortImports := false,
    apiURL := Some(url(s"https://pekko.apache.org/api/pekko-projection/${projectInfoVersion.value}/")),
    // show full stack traces and test case durations
    Test / testOptions += Tests.Argument(TestFrameworks.ScalaTest, "-oDF"),
    // -a Show stack traces and exception class name for AssertionErrors.
    // -v Log "test run started" / "test started" / "test run finished" events on log level "info" instead of "debug".
    // -q Suppress stdout for successful tests.
    Test / testOptions += Tests.Argument(TestFrameworks.JUnit, "-a", "-v", "-q"),
    Test / logBuffered := false,
    mimaPreviousArtifacts := {
      moduleName.value match {
        case name if name.endsWith("-tests") => Set.empty
        case _                               =>
          Set(
            organization.value %% moduleName.value % mimaCompareVersion)
      }
    })

  override lazy val buildSettings = Seq(
    dynverSonatypeSnapshots := true)

}
