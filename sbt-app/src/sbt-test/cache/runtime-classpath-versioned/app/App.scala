package example

import scala.jdk.CollectionConverters.*

private object Probe

@main
def main(args: String*): Unit =
  // app's own JAR must be on the run classpath once, not as both packageInternal and packageBin
  val markers = Probe.getClass.getClassLoader.getResources("app-marker.txt").asScala.toList
  assert(markers.size == 1, s"expected app-marker.txt once on the run classpath, got: $markers")
  println(Foo.greeting)
