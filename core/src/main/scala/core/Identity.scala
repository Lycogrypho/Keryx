package it.grypho.scala.keryx
package core

/** A user's name inside Keryx: 1 to 32 characters, lower-case ASCII letters, digits, `_` and `-`,
 *  starting with a letter. Case-insensitive: it is stored in lower case. */
opaque type UserAlias = String

/** Builds and reads [[UserAlias]] values. */
object UserAlias:

  /** The longest alias allowed. */
  val MaxLength: Int = 32

  private val Shape = "[a-z][a-z0-9_-]*".r

  /** An alias from text, lower-cased.
   *  @param text the alias as written
   *  @return the alias, or why the text is not one */
  def parse(text: String): Either[String, UserAlias] =
    val lower = Ascii.lower(text)
    if lower.length > MaxLength || !Shape.matches(lower) then
      Left(s"'$text' is not an alias: 1 to $MaxLength characters among a-z, 0-9, '_' and '-', starting with a letter")
    else Right(lower)

  extension (alias: UserAlias)
    /** The alias as text. */
    def value: String = alias

/** Whether a channel delivers at once or keeps messages until its client asks (DN3). */
enum ChannelMode:
  /** Keryx delivers at once: Telegram, XMPP, Signal, webhooks. */
  case Push
  /** The client polls a mailbox: MCP, the web API, the web UI. */
  case Pull

/** A kind of channel Keryx can relay over. The other channels of DN3 are added by their own
 *  entries.
 *  @param name      the name used in configuration and in `via <channel>`
 *  @param mode      push or pull
 *  @param textLimit the longest text the channel carries, in characters, if it has a limit */
enum ChannelKind(val name: String, val mode: ChannelMode, val textLimit: Option[Int]):
  /** The Telegram Bot API: 4096 characters per message. */
  case Telegram extends ChannelKind("telegram", ChannelMode.Push, Some(4096))
  /** XMPP. The protocol sets no limit, but servers do, often 64 KiB for a whole message: 8000
   *  characters stay below it even when every one is escaped. */
  case Xmpp extends ChannelKind("xmpp", ChannelMode.Push, Some(8000))
  /** An MCP client, through its mailbox. */
  case Mcp extends ChannelKind("mcp", ChannelMode.Pull, None)
  /** A program, through the web API and a mailbox of its own. */
  case Api extends ChannelKind("api", ChannelMode.Pull, None)
  /** A program that Keryx calls at its URL. It only receives: to send, a program uses another channel. */
  case Webhook extends ChannelKind("webhook", ChannelMode.Push, None)

/** Finds a [[ChannelKind]] by name. */
object ChannelKind:

  /** The channel kind with this name, in any case.
   *  @param text the name as written
   *  @return the kind, or `None` for an unknown name */
  def parse(text: String): Option[ChannelKind] =
    val lower = Ascii.lower(text)
    values.find(_.name == lower)

/** One address on one channel: a Telegram chat ID, an MCP user's alias, and so on.
 *  @param kind    the channel
 *  @param address the address on that channel, as the channel writes it */
final case class ChannelIdentity(kind: ChannelKind, address: String)

/** A configured user.
 *  @param alias                the user's name inside Keryx
 *  @param channels             the user's channels, in order of preference
 *  @param publicKey            the user's public key, Base64, for the later cryptography (DN9)
 *  @param intermediateFeedback whether the user wants a status for each channel that fails, if set
 *  @param readsMailbox         whether the user's token may read a mailbox: no status is kept for one that may not */
final case class User(alias: UserAlias, channels: List[ChannelIdentity], publicKey: Option[String] = None,
                      intermediateFeedback: Option[Boolean] = None, readsMailbox: Boolean = true):

  /** Whether the user gets intermediate statuses: as configured, else only when its preferred
   *  channel is a pull channel (DN7). */
  def wantsIntermediateFeedback: Boolean =
    intermediateFeedback.getOrElse(channels.headOption.exists(_.kind.mode == ChannelMode.Pull))

/** A named list of users: one message to it reaches every member (DN5).
 *  @param name    the group's name, in the same namespace as the users' aliases
 *  @param members its members, each once */
final case class Group(name: UserAlias, members: Seq[UserAlias])

/** ASCII-only case folding: independent of the platform's locale, where `"I".toLowerCase` can be
 *  a dotless i. */
private[core] object Ascii:

  /** The text with `A`–`Z` lowered and every other character unchanged.
   *  @param text any text
   *  @return the folded text */
  def lower(text: String): String =
    text.map(c => if c >= 'A' && c <= 'Z' then (c + ('a' - 'A')).toChar else c)
