package de.innfactory.smithy4play.sbt

import sbt.*
import sbt.Keys.*

import scala.io.Source
import scala.sys.process.*
import scala.util.Using

object Smithy4PlayCodegenPlugin extends AutoPlugin {

  object autoImport {
    val smithy4playRegistryPackage   = settingKey[String]("Package for the generated registry")
    val smithy4playRegistryName      = settingKey[String]("Name of the generated registry object")
    val smithy4playRegistryOutputDir = settingKey[File]("Output directory for the generated registry")
    val smithy4playRegistryClasspath = taskKey[Seq[File]](
      "Classpath scanned for controllers and services (default: full compile classpath). It may be narrowed to speed " +
        "up the scan, but must keep the smithy4s and smithy4play jars: their types are the supertypes the scan resolves. " +
        "Derive it from dependencyClasspath/internalDependencyClasspath; fullClasspath or exportedProducts depend on " +
        "compile and would create a cycle."
    )
  }

  import autoImport.*

  override def trigger = noTrigger

  override def requires = plugins.JvmPlugin

  private def readExistingRegistry(registrySourceFile: File): Option[String] =
    if (registrySourceFile.exists()) {
      Using(Source.fromFile(registrySourceFile))(_.mkString).toOption
    } else {
      None
    }

  private def compileRegistry(
    log: sbt.util.Logger,
    registrySourceFile: File,
    classesDir: File,
    fullClasspath: Seq[File],
    scalaInst: xsbti.compile.ScalaInstance
  ): Boolean = {
    val classpathStr = (classesDir +: fullClasspath).map(_.getAbsolutePath).mkString(java.io.File.pathSeparator)

    val compileCmd = Seq(
      "java",
      "-cp",
      scalaInst.allJars.map(_.getAbsolutePath).mkString(java.io.File.pathSeparator),
      "dotty.tools.dotc.Main",
      "-classpath",
      classpathStr,
      "-d",
      classesDir.getAbsolutePath,
      registrySourceFile.getAbsolutePath
    )

    log.info(s"[smithy4play-codegen] Compiling registry...")
    val exitCode = Process(compileCmd).!

    if (exitCode != 0) {
      log.error(s"[smithy4play-codegen] Failed to compile registry (exit code: $exitCode)")
      false
    } else {
      log.info(s"[smithy4play-codegen] Registry compiled successfully")
      true
    }
  }

  private def generateAndCompileRegistry(
    log: sbt.util.Logger,
    classesDir: File,
    registryPackage: String,
    registryName: String,
    outputDir: File,
    fullClasspath: Seq[File],
    scanClasspath: Seq[File],
    scalaInst: xsbti.compile.ScalaInstance
  ): Boolean = {
    val registrySourceFile = new File(
      outputDir,
      registryPackage.replace('.', '/') + "/" + registryName + ".scala"
    )

    log.info("[smithy4play-codegen] Scanning the classpath for controllers and services")
    val (controllers, allServices) = RegistryScanner.scan(scanClasspath)
    val matched                    = ControllerScanner.matchControllersToServices(controllers, allServices)
    val services                   = matched.flatMap(_._2) // Only services that have matching controllers

    // Generate the new content to compare
    val newContent = RegistryGenerator.generateContent(
      services = services,
      controllers = controllers,
      registryPackage = registryPackage,
      registryName = registryName
    )

    val existingContent   = readExistingRegistry(registrySourceFile)
    val needsRegeneration = !existingContent.contains(newContent)

    if (needsRegeneration) {
      val reason = if (existingContent.isEmpty) "Registry not found" else "Services or controllers changed"
      log.info(s"[smithy4play-codegen] $reason, generating registry...")

      log.info(s"[smithy4play-codegen] Found ${controllers.size} controllers")
      controllers.foreach(c => log.info(s"[smithy4play-codegen]   - ${c.fullyQualifiedName}"))

      log.info(s"[smithy4play-codegen] Matched ${services.size} services")
      services.foreach(s => log.info(s"[smithy4play-codegen]   - ${s.fullyQualifiedName}"))

      matched.foreach { case (controller, serviceOpt) =>
        serviceOpt match {
          case Some(service) =>
            log.info(s"[smithy4play-codegen] Matched ${controller.className} -> ${service.objectName}")
          case None          =>
            log.warn(
              s"[smithy4play-codegen] Controller ${controller.className} has no matching service (trait: ${controller.serviceTraitName})"
            )
        }
      }

      val outputFile = RegistryGenerator.generate(
        services = services,
        controllers = controllers,
        registryPackage = registryPackage,
        registryName = registryName,
        outputDir = outputDir
      )

      log.info(s"[smithy4play-codegen] Generated registry source: $outputFile")

      // Compile the registry immediately so it's available for tests
      compileRegistry(log, outputFile, classesDir, fullClasspath, scalaInst)
    } else {
      // An unchanged source whose class is missing or older was not compiled (failed or interrupted dotc).
      val registryClass = new File(classesDir, registryPackage.replace('.', '/') + "/" + registryName + "$.class")
      if (!registryClass.exists() || registryClass.lastModified < registrySourceFile.lastModified)
        compileRegistry(log, registrySourceFile, classesDir, fullClasspath, scalaInst)
      else true
    }
  }

  /** Changes whenever the registry may differ: a new compilation, another plugin version, other settings or a changed
    * dependency on the scanned classpath.
    */
  private def registryFingerprint(
    analysis: xsbti.compile.CompileAnalysis,
    classesDir: File,
    registryPath: String,
    scanClasspath: Seq[File]
  ): String = {
    val lastCompilation = analysis.readCompilations().getAllCompilations.map(_.getStartTime).foldLeft(0L)(math.max)
    // Path and mtime: a publishLocal of the same version also counts as another plugin.
    val pluginJar       = Option(getClass.getProtectionDomain.getCodeSource)
      .flatMap(source => Option(source.getLocation))
      .map { location =>
        scala.util
          .Try(new File(location.toURI))
          .toOption
          .map(jar => s"${jar.getAbsolutePath}:${jar.lastModified}")
          .getOrElse(location.toString)
      }
      .getOrElse("")
    val ownClasses      = classesDir.getCanonicalFile
    val entries         = scanClasspath.filterNot(_.getCanonicalFile == ownClasses).map { entry =>
      if (entry.isDirectory) {
        val files = (PathFinder(entry) ** "*.class").get()
        s"${entry.getAbsolutePath}:${files.size}:${files.map(_.lastModified).foldLeft(0L)(math.max)}"
      } else s"${entry.getAbsolutePath}:${entry.lastModified}:${entry.length}"
    }
    val input           = (Seq(lastCompilation.toString, pluginJar, registryPath) ++ entries).mkString("\n")
    java.security.MessageDigest
      .getInstance("SHA-256")
      .digest(input.getBytes("UTF-8"))
      .map("%02x".format(_))
      .mkString
  }

  override def projectSettings: Seq[Setting[_]] = Seq(
    smithy4playRegistryPackage   := "generated",
    smithy4playRegistryName      := "Smithy4PlayGeneratedRegistry",
    smithy4playRegistryOutputDir := (Compile / sourceManaged).value,
    smithy4playRegistryClasspath := (Compile / classDirectory).value +: (Compile / dependencyClasspath).value.map(
      _.data
    ),

    // After compilation, generate and compile the registry
    Compile / compile := {
      val analysis        = (Compile / compile).value
      val log             = streams.value.log
      val classesDir      = (Compile / classDirectory).value
      val registryPackage = smithy4playRegistryPackage.value
      val registryName    = smithy4playRegistryName.value
      val outputDir       = smithy4playRegistryOutputDir.value
      val fullClasspath   = (Compile / dependencyClasspath).value.map(_.data)
      val scanClasspath   = smithy4playRegistryClasspath.value
      val scalaInst       = Keys.scalaInstance.value
      val compiled        = (Compile / compileIncremental).value.hasModified
      val markerFile      = streams.value.cacheDirectory / "smithy4play-registry-fingerprint"

      val registryPath  = registryPackage.replace('.', '/') + "/" + registryName
      val fingerprint   = registryFingerprint(analysis, classesDir, registryPath, scanClasspath)
      val registryReady = new File(outputDir, registryPath + ".scala").exists() &&
        new File(classesDir, registryPath + "$.class").exists() &&
        markerFile.exists() && IO.read(markerFile) == fingerprint

      // The fingerprint is written only after a successful run, so an interrupted or failed one is repeated.
      if (compiled || !registryReady) {
        IO.delete(markerFile)
        val ok = generateAndCompileRegistry(
          log,
          classesDir,
          registryPackage,
          registryName,
          outputDir,
          fullClasspath,
          scanClasspath,
          scalaInst
        )
        if (ok) IO.write(markerFile, fingerprint)
      } else {
        log.debug("[smithy4play-codegen] Registry is up to date, scan skipped")
      }

      analysis
    }
  )
}
