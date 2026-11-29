/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt.internal.client

import verify.BasicTestSuite

object NetworkClientParseArgsTest extends BasicTestSuite:

  private def parse(args: String*): NetworkClient.Arguments =
    NetworkClient.parseArgs(args.toArray)

  // -- Value-taking launcher flags --

  test("-mem 10000 compile drops -mem and its value"):
    val result = parse("-mem", "10000", "compile")
    assert(!result.sbtArguments.contains("-mem"))
    assert(!result.sbtArguments.contains("10000"))
    assert(!result.commandArguments.contains("-mem"))
    assert(!result.commandArguments.contains("10000"))
    assert(result.commandArguments.contains("compile"))

  test("--mem 10000 compile drops --mem and its value"):
    val result = parse("--mem", "10000", "compile")
    assert(!result.sbtArguments.contains("--mem"))
    assert(!result.sbtArguments.contains("10000"))
    assert(result.commandArguments.contains("compile"))

  test("-jvm-debug 5005 compile drops both flag and port"):
    val result = parse("-jvm-debug", "5005", "compile")
    assert(!result.sbtArguments.contains("-jvm-debug"))
    assert(!result.sbtArguments.contains("5005"))
    assert(!result.commandArguments.contains("-jvm-debug"))
    assert(!result.commandArguments.contains("5005"))
    assert(result.commandArguments.contains("compile"))

  test("-java-home /path/to/jdk compile drops both"):
    val result = parse("-java-home", "/path/to/jdk", "compile")
    assert(!result.sbtArguments.contains("-java-home"))
    assert(!result.sbtArguments.contains("/path/to/jdk"))
    assert(!result.commandArguments.contains("-java-home"))
    assert(!result.commandArguments.contains("/path/to/jdk"))
    assert(result.commandArguments.contains("compile"))

  test("-mem at end of args with no value does not crash"):
    val result = parse("-mem")
    assert(!result.sbtArguments.contains("-mem"))
    assert(result.commandArguments.isEmpty)

  // -- No-value launcher flags --

  test("--client compile drops --client"):
    val result = parse("--client", "compile")
    assert(!result.sbtArguments.contains("--client"))
    assert(!result.commandArguments.contains("--client"))
    assert(result.commandArguments.contains("compile"))

  test("-client compile drops -client"):
    val result = parse("-client", "compile")
    assert(!result.sbtArguments.contains("-client"))
    assert(!result.commandArguments.contains("-client"))
    assert(result.commandArguments.contains("compile"))

  test("-debug is dropped"):
    val result = parse("-debug", "compile")
    assert(!result.sbtArguments.contains("-debug"))
    assert(!result.commandArguments.contains("-debug"))
    assert(result.commandArguments.contains("compile"))

  test("-batch is dropped"):
    val result = parse("-batch", "compile")
    assert(!result.sbtArguments.contains("-batch"))
    assert(result.commandArguments.contains("compile"))

  test("-allow-empty remains in sbtArguments and is not a sbt command"):
    val result = parse("-allow-empty", "compile")
    assert(result.sbtArguments.contains("-allow-empty"))
    assert(!result.commandArguments.contains("-allow-empty"))
    assert(result.commandArguments.contains("compile"))

  test("--allow-empty remains in sbtArguments and is not a sbt command"):
    val result = parse("--allow-empty", "compile")
    assert(result.sbtArguments.contains("--allow-empty"))
    assert(!result.commandArguments.contains("--allow-empty"))
    assert(result.commandArguments.contains("compile"))

  test("-sbt-create remains in sbtArguments and is not a sbt command"):
    val result = parse("-sbt-create", "compile")
    assert(result.sbtArguments.contains("-sbt-create"))
    assert(!result.commandArguments.contains("-sbt-create"))
    assert(result.commandArguments.contains("compile"))

  test("--sbt-create remains in sbtArguments and is not a sbt command"):
    val result = parse("--sbt-create", "compile")
    assert(result.sbtArguments.contains("--sbt-create"))
    assert(!result.commandArguments.contains("--sbt-create"))
    assert(result.commandArguments.contains("compile"))

  test("compile --allow-empty keeps --allow-empty in sbtArguments"):
    val result = parse("compile", "--allow-empty")
    assert(result.sbtArguments.contains("--allow-empty"))
    assert(!result.commandArguments.contains("--allow-empty"))
    assert(result.commandArguments.contains("compile"))

  // -- Eq-syntax flags and -J* --

  test("--supershell=false is dropped"):
    val result = parse("--supershell=false", "compile")
    assert(!result.sbtArguments.exists(_.contains("supershell")))
    assert(result.commandArguments.contains("compile"))

  private def withClearedProps[A](keys: String*)(f: => A): A =
    val saved = keys.map(k => k -> sys.props.get(k))
    keys.foreach(sys.props -= _)
    try f
    finally
      saved.foreach:
        case (k, Some(v)) => sys.props(k) = v
        case (k, None)    => sys.props -= k

  test("--color=never sets sbt.color=never for the client only"):
    withClearedProps("sbt.color"):
      val result = parse("--color=never", "compile")
      assert(sys.props.get("sbt.color").contains("never"))
      assert(!result.sbtArguments.exists(_.contains("color")))
      assert(result.commandArguments == Seq("compile"))

  test("-color=false sets sbt.color=false for the client only"):
    withClearedProps("sbt.color"):
      parse("-color=false", "compile")
      assert(sys.props.get("sbt.color").contains("false"))

  test("--no-colors sets sbt.log.noformat=true for the client only"):
    withClearedProps("sbt.log.noformat"):
      val result = parse("--no-colors", "compile")
      assert(sys.props.get("sbt.log.noformat").contains("true"))
      assert(!result.sbtArguments.exists(_.contains("noformat")))
      assert(result.commandArguments == Seq("compile"))

  test("-no-colors sets sbt.log.noformat=true for the client only"):
    withClearedProps("sbt.log.noformat"):
      parse("-no-colors", "compile")
      assert(sys.props.get("sbt.log.noformat").contains("true"))

  test("-J-Xmx2G is forwarded to the forked server script, not to sbt"):
    val result = parse("-J-Xmx2G", "compile")
    val cmd = NetworkClient.serverCommand(result)
    assert(!result.sbtArguments.contains("-J-Xmx2G"))
    assert(result.commandArguments == Seq("compile"))
    assert(cmd.contains("-J-Xmx2G"), cmd.toString)
    assert(cmd.indexOf("-J-Xmx2G") < cmd.indexOf("--server"), cmd.toString)

  test("-J after a command is forwarded to the forked server script"):
    val result = parse("compile", "-J-Xmx2G")
    val cmd = NetworkClient.serverCommand(result)
    assert(result.commandArguments == Seq("compile"))
    assert(cmd.contains("-J-Xmx2G"), cmd.toString)

  test("-J inside a quoted command stays part of the command"):
    val result = parse("run -J-foo")
    val cmd = NetworkClient.serverCommand(result)
    assert(result.commandArguments == Seq("run", "-J-foo"))
    assert(!cmd.contains("-J-foo"), cmd.toString)
    assert(!cmd.contains("-foo"), cmd.toString)

  test("a bare -J is dropped"):
    val result = parse("-J", "compile")
    assert(result.launcherValueArgs.isEmpty)
    assert(!result.sbtArguments.contains("-J"))
    assert(result.commandArguments == Seq("compile"))

  test("-J heap option reaches the forked server JVM when using a launcher jar"):
    val result = parse("--sbt-launch-jar", "/tmp/sbt-launch.jar", "-J-Xmx2G", "compile")
    val cmd = NetworkClient.serverCommand(result)
    assert(cmd.contains("-Xmx2G"), cmd.toString)
    assert(cmd.indexOf("-Xmx2G") < cmd.indexOf("-jar"), cmd.toString)
    assert(!cmd.contains("-J-Xmx2G"), cmd.toString)

  // -- Flags that should be preserved --

  test("-Dfoo=bar compile forwards -D property to sbtArguments"):
    val result = parse("-Dfoo=bar", "compile")
    assert(result.sbtArguments.exists(_.contains("-Dfoo=bar")))
    assert(result.commandArguments.contains("compile"))

  test("-bsp is still recognized"):
    val result = parse("-bsp")
    assert(result.bsp)

  // -- --no-server and --autostart= set sbt.server.autostart --

  test("--no-server sets sbt.server.autostart=false"):
    try
      sys.props -= "sbt.server.autostart"
      parse("--no-server", "compile")
      assert(sys.props.get("sbt.server.autostart").contains("false"))
    finally sys.props -= "sbt.server.autostart"

  test("-no-server sets sbt.server.autostart=false"):
    try
      sys.props -= "sbt.server.autostart"
      parse("-no-server", "compile")
      assert(sys.props.get("sbt.server.autostart").contains("false"))
    finally sys.props -= "sbt.server.autostart"

  test("--autostart=false sets sbt.server.autostart=false"):
    try
      sys.props -= "sbt.server.autostart"
      val result = parse("--autostart=false", "compile")
      assert(sys.props.get("sbt.server.autostart").contains("false"))
      assert(!result.sbtArguments.exists(_.contains("autostart")))
      assert(result.commandArguments.contains("compile"))
    finally sys.props -= "sbt.server.autostart"

  test("--autostart=true sets sbt.server.autostart=true"):
    try
      sys.props -= "sbt.server.autostart"
      parse("--autostart=true", "compile")
      assert(sys.props.get("sbt.server.autostart").contains("true"))
    finally sys.props -= "sbt.server.autostart"

  test("--sbt-launch-jar is preserved"):
    val result = parse("--sbt-launch-jar", "/path/to/sbt-launch.jar", "compile")
    assert(result.sbtLaunchJar.contains("/path/to/sbt-launch.jar"))
    assert(result.commandArguments.contains("compile"))

  test("--sbt-script is preserved"):
    val result = parse("--sbt-script", "/usr/bin/sbt", "compile")
    assert(result.sbtScript == "/usr/bin/sbt")
    assert(result.commandArguments.contains("compile"))

  // -- Combined / integration --

  test("combined: -mem 10000 -Dfoo=bar compile test"):
    val result = parse("-mem", "10000", "-Dfoo=bar", "compile", "test")
    assert(!result.sbtArguments.contains("-mem"))
    assert(!result.sbtArguments.contains("10000"))
    assert(result.sbtArguments.exists(_.contains("-Dfoo=bar")))
    assert(result.launcherValueArgs == Seq("-mem", "10000"))
    assert(result.commandArguments.contains("compile"))
    assert(result.commandArguments.contains("test"))

  test("combined: --client -batch -java-home /jdk --color=never -Dfoo=bar compile"):
    val result =
      parse("--client", "-batch", "-java-home", "/jdk", "--color=never", "-Dfoo=bar", "compile")
    assert(!result.sbtArguments.contains("--client"))
    assert(!result.sbtArguments.contains("-batch"))
    assert(!result.sbtArguments.contains("-java-home"))
    assert(!result.sbtArguments.contains("/jdk"))
    assert(!result.sbtArguments.exists(_.contains("color=never")))
    assert(result.sbtArguments.exists(_.contains("-Dfoo=bar")))
    assert(result.launcherValueArgs == Seq("-java-home", "/jdk"))
    assert(result.commandArguments.contains("compile"))
    assert(result.commandArguments.size == 1)

  // -- Launcher value flags are captured for a forked server (#9418) --

  test("-java-home /path is captured in launcherValueArgs for propagation"):
    val result = parse("-java-home", "/path/to/jdk", "compile")
    assert(result.launcherValueArgs == Seq("-java-home", "/path/to/jdk"))

  test("--java-home=/path is consumed, not forwarded, and captured as flag + value"):
    val result = parse("--java-home=/path/to/jdk", "compile")
    assert(!result.sbtArguments.exists(_.contains("java-home")))
    assert(!result.commandArguments.exists(_.contains("java-home")))
    assert(result.launcherValueArgs == Seq("--java-home", "/path/to/jdk"))
    assert(result.commandArguments.contains("compile"))

  test("--java-home=/path does not leak a bare -- into forwarded args"):
    val result = parse("--java-home=/usr/lib/jvm/java-17", "scalafmtCheckAll")
    assert(!result.sbtArguments.exists(_.startsWith("--java-home")))
    assert(result.commandArguments == Seq("scalafmtCheckAll"))

  test("-mem=10000 eq-form is consumed and captured as flag + value"):
    val result = parse("-mem=10000", "compile")
    assert(!result.sbtArguments.exists(_.contains("mem")))
    assert(result.launcherValueArgs == Seq("-mem", "10000"))
    assert(result.commandArguments.contains("compile"))

  test("--java-home= with an empty value is consumed but not propagated"):
    val result = parse("--java-home=", "compile")
    assert(!result.sbtArguments.exists(_.contains("java-home")))
    assert(result.launcherValueArgs.isEmpty)
    assert(result.commandArguments == Seq("compile"))

  test("-java-home with a spaced path keeps the path intact"):
    val result = parse("-java-home", "C:\\Program Files\\Java\\jdk-17", "compile")
    assert(result.launcherValueArgs == Seq("-java-home", "C:\\Program Files\\Java\\jdk-17"))
    assert(result.commandArguments == Seq("compile"))

  test("--java-home= with a spaced path keeps the path intact"):
    val result = parse("--java-home=C:\\Program Files\\Java\\jdk-17", "compile")
    assert(result.launcherValueArgs == Seq("--java-home", "C:\\Program Files\\Java\\jdk-17"))
    assert(result.commandArguments == Seq("compile"))

  test("a single arg joining a flag and its value is still split and captured"):
    val result = parse("-mem 10000", "compile")
    assert(result.launcherValueArgs == Seq("-mem", "10000"))
    assert(result.commandArguments == Seq("compile"))

  test("serverCommand propagates -java-home to the forked server before --server"):
    val args = parse("-java-home", "/opt/jdk17", "compile")
    val cmd = NetworkClient.serverCommand(args)
    val jh = cmd.indexOf("-java-home")
    assert(jh >= 0, cmd.toString)
    assert(cmd(jh + 1) == "/opt/jdk17", cmd.toString)
    assert(jh < cmd.indexOf("--server"), cmd.toString)

  test("a value flag with no value is dropped, not propagated as a dangling flag"):
    val result = parse("-java-home")
    assert(result.launcherValueArgs.isEmpty)
    assert(result.commandArguments.isEmpty)

  test("extra whitespace in a value does not leave a stray leading space"):
    val result = parse("-mem", " 10000", "compile")
    assert(result.launcherValueArgs == Seq("-mem", "10000"))
    assert(result.commandArguments == Seq("compile"))

  test("only shutdown with --force or -f alone asks for a forced shutdown"):
    assert(NetworkClient.isForceShutdown(Seq("shutdown", "--force")))
    assert(NetworkClient.isForceShutdown(Seq("shutdown", "-f")))
    assert(!NetworkClient.isForceShutdown(Seq("shutdown")))
    assert(!NetworkClient.isForceShutdown(Seq("--force", "shutdown")))
    assert(!NetworkClient.isForceShutdown(Seq("shutdown", "--force", "compile")))
    assert(!NetworkClient.isForceShutdown(Seq("compile", "-f")))

end NetworkClientParseArgsTest
