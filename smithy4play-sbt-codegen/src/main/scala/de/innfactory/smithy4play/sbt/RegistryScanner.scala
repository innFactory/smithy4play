package de.innfactory.smithy4play.sbt

import io.github.classgraph.{ ClassGraph, ScanResult }

import java.io.File
import scala.util.Using

object RegistryScanner {

  /** Scans the classpath once and returns its controllers and their services. */
  def scan(classpathEntries: Seq[File]): (List[ScannedController], List[ScannedService]) =
    withScanResult(classpathEntries)(result =>
      (ControllerScanner.fromScanResult(result), ServiceScanner.fromScanResult(result))
    ).getOrElse((Nil, Nil))

  private[sbt] def withScanResult[A](classpathEntries: Seq[File])(f: ScanResult => A): Option[A] = {
    val existingPaths = classpathEntries.filter(_.exists()).map(_.getAbsolutePath)
    if (existingPaths.isEmpty) None
    else
      Some(
        Using.resource(
          new ClassGraph()
            .overrideClasspath(existingPaths: _*)
            .enableClassInfo()
            .scan()
        )(f)
      )
  }
}
