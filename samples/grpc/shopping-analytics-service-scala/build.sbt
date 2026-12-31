/*
 * SPDX-License-Identifier: CC0-1.0
 *
 * Derived from an Akka sample by Lightbend, which was released under CC0 1.0 (public domain).
 */

name := "shopping-analytics-service"

organization := "org.apache.pekko.samples"
organizationHomepage := Some(url("https://pekko.apache.org"))
licenses := Seq(("CC0", url("https://creativecommons.org/publicdomain/zero/1.0")))

// for snapshot versions of Pekko Projection
resolvers += "apache-snapshot-repository".at("https://repository.apache.org/content/groups/snapshots/")

scalaVersion := "2.13.18"

Compile / scalacOptions ++= Seq(
  "-release:17",
  "-deprecation",
  "-feature",
  "-unchecked",
  "-Xlog-reflective-calls",
  "-Xlint")
Compile / javacOptions ++= Seq("-Xlint:unchecked", "-Xlint:deprecation")

Test / parallelExecution := false
Test / testOptions += Tests.Argument("-oDF")
Test / logBuffered := false

run / fork := true
// needed by the Agrona library that is used by Artery, the remoting of the Pekko Cluster
val AgronaJavaOption = "--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED"
run / javaOptions += AgronaJavaOption
// pass along config selection to forked jvm
run / javaOptions ++=
  sys.props
    .get("config.resource")
    .fold(Seq.empty[String])(res => Seq(s"-Dconfig.resource=$res"))
Global / cancelable := false // ctrl-c

val PekkoVersion = "2.1.0"
val PekkoHttpVersion = "2.0.1"
val PekkoManagementVersion = "2.0.0"
val PekkoPersistenceR2dbcVersion = "2.0.0"
val PekkoProjectionVersion =
  sys.props.getOrElse("pekko-projection.version", "2.0.0")

enablePlugins(PekkoGrpcPlugin)

enablePlugins(JavaAppPackaging, DockerPlugin)
Universal / javaOptions += s"-J$AgronaJavaOption"
dockerBaseImage := "docker.io/library/eclipse-temurin:17-jre"
dockerUsername := sys.props.get("docker.username")
dockerRepository := sys.props.get("docker.registry")
dockerBuildxPlatforms := Seq("linux/amd64")
dockerUpdateLatest := true
ThisBuild / dynverSeparator := "-"

libraryDependencies ++= Seq(
  // 1. Basic dependencies for a clustered application
  "org.apache.pekko" %% "pekko-stream" % PekkoVersion,
  "org.apache.pekko" %% "pekko-cluster-typed" % PekkoVersion,
  "org.apache.pekko" %% "pekko-cluster-sharding-typed" % PekkoVersion,
  "org.apache.pekko" %% "pekko-actor-testkit-typed" % PekkoVersion % Test,
  "org.apache.pekko" %% "pekko-stream-testkit" % PekkoVersion % Test,
  // Pekko Management powers Health Checks and Pekko Cluster Bootstrapping
  "org.apache.pekko" %% "pekko-management" % PekkoManagementVersion,
  "org.apache.pekko" %% "pekko-http" % PekkoHttpVersion,
  "org.apache.pekko" %% "pekko-http-spray-json" % PekkoHttpVersion,
  "org.apache.pekko" %% "pekko-management-cluster-http" % PekkoManagementVersion,
  "org.apache.pekko" %% "pekko-management-cluster-bootstrap" % PekkoManagementVersion,
  "org.apache.pekko" %% "pekko-discovery-kubernetes-api" % PekkoManagementVersion,
  "org.apache.pekko" %% "pekko-discovery" % PekkoVersion,
  // Common dependencies for logging and testing
  "org.apache.pekko" %% "pekko-slf4j" % PekkoVersion,
  "ch.qos.logback" % "logback-classic" % "1.6.10",
  "org.scalatest" %% "scalatest" % "3.2.20" % Test,
  // 2. Using Pekko Persistence
  "org.apache.pekko" %% "pekko-persistence-typed" % PekkoVersion,
  "org.apache.pekko" %% "pekko-serialization-jackson" % PekkoVersion,
  "org.apache.pekko" %% "pekko-persistence-r2dbc" % PekkoPersistenceR2dbcVersion,
  "org.postgresql" % "r2dbc-postgresql" % "1.1.4.RELEASE",
  "org.apache.pekko" %% "pekko-persistence-testkit" % PekkoVersion % Test,
  // 3. Querying or projecting data from Pekko Persistence
  "org.apache.pekko" %% "pekko-projection-r2dbc" % PekkoProjectionVersion,
  "org.apache.pekko" %% "pekko-persistence-query" % PekkoVersion,
  "org.apache.pekko" %% "pekko-projection-grpc" % PekkoProjectionVersion,
  "org.apache.pekko" %% "pekko-projection-eventsourced" % PekkoProjectionVersion,
  "org.apache.pekko" %% "pekko-projection-testkit" % PekkoProjectionVersion % Test)
