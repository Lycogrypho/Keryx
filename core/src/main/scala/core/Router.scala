package it.grypho.scala.keryx
package core

/** Where a message goes: the recipient and its channels to try, in order.
 *  @param recipient the recipient
 *  @param channels  its channels, in order of preference, filtered to the one the sender asked for */
final case class Route(recipient: User, channels: List[ChannelIdentity])

/** Why a message cannot be routed.
 *  @param message the text the sender gets */
enum RouteError(val message: String):
  /** The recipient is unknown, forbidden to the sender, or not an alias: one error for all three,
   *  so no sender can probe the configuration (DN1). */
  case UnknownRecipient extends RouteError(RouteError.UnknownRecipientText)
  /** The sender named a channel the recipient does not have.
   *  @param kind the channel named */
  case ChannelUnavailable(kind: ChannelKind) extends RouteError(s"the recipient has no ${kind.name} channel")

/** The texts of [[RouteError]]. */
object RouteError:

  /** The one text for an unknown, forbidden or malformed recipient. */
  inline val UnknownRecipientText = "unknown recipient"

/** The relay policy (DN3): resolves identities to users, checks the access list, and picks the
 *  channel order. Pure, so the whole policy is tested without a network.
 *  @param directory the configured users
 *  @param access    who may write to whom */
final class Router(directory: Directory, access: AccessPolicy):

  /** The user an authenticated channel identity belongs to.
   *  @param identity the identity as the channel asserted it
   *  @return the user, or `None` for a stranger, whose request is ignored (DN1) */
  def sender(identity: ChannelIdentity): Option[User] =
    directory.identify(identity).flatMap(directory.user)

  /** The route of a message.
   *  @param sender the sender, already identified
   *  @param to     the recipient as the sender wrote it
   *  @param via    the channel the sender asked for, if any
   *  @return the route, or why there is none */
  def route(sender: UserAlias, to: String, via: Option[ChannelKind]): Either[RouteError, Route] =
    for
      alias     <- UserAlias.parse(to).left.map(_ => RouteError.UnknownRecipient)
      recipient <- directory.user(alias).filter(r => access.mayWrite(sender, r.alias)).toRight(RouteError.UnknownRecipient)
      channels   = via.fold(recipient.channels)(k => recipient.channels.filter(_.kind == k))
      _         <- Either.cond(channels.nonEmpty, (), via.fold(RouteError.UnknownRecipient)(RouteError.ChannelUnavailable(_)))
    yield Route(recipient, channels)

  /** The recipients a sender may address, in alias order.
   *  @param sender the sender
   *  @return the recipients */
  def recipients(sender: UserAlias): Seq[UserAlias] = access.recipients(sender)

/** A [[Directory]] over a fixed list of users, as loaded from the configuration.
 *  @param users the users; aliases and identities are unique, which the configuration checks */
final class StaticDirectory(val users: Seq[User]) extends Directory:

  private val byAlias    = users.map(u => u.alias -> u).toMap
  private val byIdentity = users.flatMap(u => u.channels.map(_ -> u.alias)).toMap

  def user(alias: UserAlias): Option[User] = byAlias.get(alias)

  def identify(identity: ChannelIdentity): Option[UserAlias] = byIdentity.get(identity)
