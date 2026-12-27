package sbt.internal.util.appmacro

import sjsonnew.{ Builder, HashWriter }

object TupleHashWriter:
  def apply[T <: Tuple](writers: List[HashWriter[Any]]): HashWriter[T] =
    new HashWriter[T]:
      override def write[J](value: T, builder: Builder[J]): Unit =
        builder.beginArray()
        val values = value.productIterator
        writers.foreach: writer =>
          writer.write(values.next(), builder)
        builder.endArray()
