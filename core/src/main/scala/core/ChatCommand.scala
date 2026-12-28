package it.grypho.scala.keryx
package core

/** A command typed on a chat channel (DN6). Shared by every chat adapter. */
enum ChatCommand:
  /** Relay a message.
   *  @param to   the recipient as written
   *  @param via  the channel asked for, if any
   *  @param text the message, as written */
  case Send(to: String, via: Option[ChannelKind], text: String)
  /** List the recipients the sender may address. */
  case Who
  /** Show the usage. */
  case Help
  /** Text that is not a command: the answer when it is a native reply, else worth the usage reply.
   *  @param text the text */
  case Plain(text: String)
  /** Not a command Keryx understands.
   *  @param reason why, for the usage reply */
  case Invalid(reason: String)

/** The chat syntax: `/to <alias|group> [via <channel>] <text>`, `/who`, `/help`. */
object ChatCommand:

  /** What starts every text Keryx itself writes on a chat channel, so it is not taken for a user's. */
  val ReplyPrefix: String = "keryx: "

  /** The usage reply. */
  val Usage: String =
    "/to <alias|group> [via <channel>] <text> sends a message; a reply to a relayed message goes to its sender; " +
    "/who lists whom you may write to; /help shows this."

  private val Words  = """(?s)(\S+)\s*(.*)""".r
  private val NoText = "write the text after the recipient: /to <alias|group> [via <channel>] <text>"

  /** Reads a chat message.
   *  @param input the message as received
   *  @return the command */
  def parse(input: String): ChatCommand =
    input.trim match
      case Words(word, rest) if word.startsWith("/") =>
        Ascii.lower(word.takeWhile(_ != '@')) match
          case "/to"              => send(rest)
          case "/who"             => Who
          case "/help" | "/start" => Help
          case other              => Invalid(s"unknown command $other")
      case other => Plain(other)

  private def send(rest: String): ChatCommand = rest match
    case Words(to, afterTo) =>
      val (via, text) = afterTo match
        case Words(v, Words(channel, body)) if Ascii.lower(v) == "via" && ChannelKind.parse(channel).isDefined =>
          (ChannelKind.parse(channel), body)
        case body => (None, body)
      if text.trim.isEmpty then Invalid(NoText) else Send(to, via, text)
    case _ => Invalid(NoText)
