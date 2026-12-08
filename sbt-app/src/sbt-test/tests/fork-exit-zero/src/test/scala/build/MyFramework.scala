package build

import _root_.sbt.testing._

class MyFramework extends sbt.testing.Framework {
  def fingerprints = Array(new AnnotatedFingerprint { def isModule = true; def annotationName = "my" })
  def name = "my"
  def runner(args: Array[String], remoteArgs: Array[String], testClassLoader: ClassLoader): Runner =
    new MyRunner(args, remoteArgs, testClassLoader)
}

class MyRunner(
  val args: Array[String],
  val remoteArgs: Array[String],
  val testClassLoader: ClassLoader) extends sbt.testing.Runner {

  def tasks(taskDefs: Array[TaskDef]): Array[Task] = taskDefs.map(MyTask)
  def done(): String = ""

  private case class MyTask(taskDef: TaskDef) extends Task {
    def tags = Array.empty[String]
    def execute(handler: EventHandler, loggers: Array[Logger]): Array[Task] = {
      sys.props.get("exit.mode") match {
        // End the forked JVM before the suite reports, with exit code 0 (#10173)
        case Some("exit0") => System.exit(0)
        // Same, skipping shutdown hooks
        case Some("halt0") => Runtime.getRuntime.halt(0)
        case _             => ()
      }
      handler.handle(new Event {
        def fullyQualifiedName = taskDef.fullyQualifiedName
        def fingerprint        = taskDef.fingerprint
        def selector           = new SuiteSelector
        def status             = Status.Success
        def throwable          = new OptionalThrowable
        def duration           = 0L
      })
      Array.empty
    }
  }
}
