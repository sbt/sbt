// Logs through the task logger, which the server relays to clients as build/logMessage.
val logMarker = inputKey[Unit]("Logs the given marker for the client subscription tests.")

logMarker := {
  val marker = Def.spaceDelimited("<marker>").parsed.mkString(" ")
  streams.value.log.info(s"marker: $marker")
}
