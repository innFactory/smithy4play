package de.innfactory.smithy4play.sbt

import io.github.classgraph.{ ClassInfo, ScanResult }

import java.io.File
import scala.jdk.CollectionConverters.*

case class ScannedService(
  objectName: String,
  packageName: String
) {
  def fullyQualifiedName: String = s"$packageName.$objectName"
}

object ServiceScanner {

  def scan(classpathEntries: Seq[File]): List[ScannedService] =
    RegistryScanner.withScanResult(classpathEntries)(fromScanResult).getOrElse(Nil)

  def fromScanResult(scanResult: ScanResult): List[ScannedService] =
    scanResult
      .getClassesImplementing("smithy4s.Service")
      .asScala
      .toList
      .filter(_.getName.endsWith("Gen$"))
      .flatMap(classInfoToService)

  private def classInfoToService(classInfo: ClassInfo): Option[ScannedService] = {
    val fullName = classInfo.getName

    if (!fullName.endsWith("$")) {
      return None
    }

    val objectName  = fullName.split('.').last.stripSuffix("$")
    val packageName = fullName.split('.').dropRight(1).mkString(".")

    Some(
      ScannedService(
        objectName = objectName,
        packageName = packageName
      )
    )
  }
}
