import sjsonnew.{ Builder, HashWriter }

object Issue9408:
  case class SomeProp(v: Option[Int], y: Option[String])

  given HashWriter[SomeProp] with
    override def write[J](value: SomeProp, builder: Builder[J]): Unit =
      value.v match
        case Some(v) => builder.writeInt(v)
        case None    => builder.writeNull()
      value.y match
        case Some(y) => builder.writeString(y)
        case None    => builder.writeNull()
