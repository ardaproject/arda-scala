package org.ardaproject.sarati

/** Target for formatter text output.
  *
  * A formatter writes text to the sink in emission order; the sink decides whether to append to a
  * `StringBuilder`, count bytes, or forward chunks to a file or socket. The caller controls
  * retention. Streaming bounds retained memory by the sink; it does not bound the emitted byte
  * count. Indented formatter output is Θ(depth²) bytes in the nesting depth because each level
  * repeats its indentation on its own line. The stack-safety tests stream 50,000-depth compact and
  * indent-0 outputs through sinks and a 50,000-depth TOML subtable chain through a counting sink.
  */
trait StringSink {

  /** Receives the next chunk of formatter text in emission order. */
  def write(text: String): Unit
}

object StringSink {

  /** A sink that appends each chunk to `builder`. */
  def forBuilder(builder: StringBuilder): StringSink = new StringSink {
    def write(text: String): Unit = {
      builder.append(text)
      ()
    }
  }
}
