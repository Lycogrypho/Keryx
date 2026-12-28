package it.grypho.scala.keryx
package core

/** One recipient of a message and its channels to try, in order.
 *  @param recipient the recipient
 *  @param channels  its channels, in order of preference, filtered to the one the sender asked for */
final case class Destination(recipient: User, channels: List[ChannelIdentity])

/** Where a message goes.
 *  @param to           the user or group the sender addressed
 *  @param destinations the recipients: the user, or the group's members without the sender */
final case class Route(to: UserAlias, destinations: List[Destination])

/** Why a message cannot be routed.
 *  @param message the text the sender gets */
enum RouteError(val message: String):
  /** The recipient is unknown, forbidden to the sender, or not an alias: one error for all three,
   *  so no sender can probe the configuration (DN1). */
  case UnknownRecipient extends RouteError(RouteError.UnknownRecipientText)
  /** The sender named a channel the recipient does not have.
   *  @param kind the channel named */
  case ChannelUnavailable(kind: ChannelKind) extends RouteError(s"the recipient has no ${kind.name} channel")
  /** The sender named a channel that some member of the group does not have.
   *  @param kind the channel named */
  case MemberWithoutChannel(kind: ChannelKind)
      extends RouteError(s"not every member of the group has a ${kind.name} channel")
  /** The sender addressed a group whose only member is the sender. */
  case NobodyElse extends RouteError("you are the only member of the group")

/** The texts of [[RouteError]]. */
object RouteError:

  /** The one text for an unknown, forbidden or malformed recipient. */
  inline val UnknownRecipientText = "unknown recipient"

/** The relay policy (DN3): resolves identities to users, checks the access list, and picks the
 *  channel order. Pure, so the whole policy is tested without a network.
 *  @param directory the configured users and groups
 *  @param access    who may write to whom */
final class Router(directory: Directory, access: AccessPolicy):

  /** The user an authenticated channel identity belongs to.
   *  @param identity the identity as the channel asserted it
   *  @return the user, or `None` for a stranger, whose request is ignored (DN1) */
  def sender(identity: ChannelIdentity): Option[User] =
    directory.identify(identity).flatMap(directory.user)

  /** The route of a message.
   *  @param sender the sender, already identified
   *  @param to     the user or group as the sender wrote it
   *  @param via    the channel the sender asked for, if any
   *  @return the route, or why there is none */
  def route(sender: UserAlias, to: String, via: Option[ChannelKind]): Either[RouteError, Route] =
    UserAlias.parse(to).toOption.flatMap { name =>
      directory.user(name).filter(_ => access.mayWrite(sender, name)).map(toUser(_, via))
        .orElse(directory.group(name).filter(_ => access.mayAddress(sender, name)).map(toGroup(sender, _, via)))
    }.getOrElse(Left(RouteError.UnknownRecipient))

  private def destination(user: User, via: Option[ChannelKind]): Destination =
    Destination(user, via.fold(user.channels)(k => user.channels.filter(_.kind == k)))

  private def toUser(user: User, via: Option[ChannelKind]): Either[RouteError, Route] =
    val d = destination(user, via)
    Either.cond(d.channels.nonEmpty, Route(user.alias, List(d)),
                via.fold(RouteError.UnknownRecipient)(RouteError.ChannelUnavailable(_)))

  /** The route to a group: all its other members or none, so a channel some member lacks is refused
   *  rather than leaving that member out in silence. */
  private def toGroup(sender: UserAlias, group: Group, via: Option[ChannelKind]): Either[RouteError, Route] =
    val others = group.members.filterNot(_ == sender).flatMap(directory.user).map(destination(_, via)).toList
    if others.isEmpty then Left(RouteError.NobodyElse)
    else via.filter(_ => others.exists(_.channels.isEmpty)).map(RouteError.MemberWithoutChannel(_))
      .toLeft(Route(group.name, others))

  /** The recipients a sender may address, in alias order.
   *  @param sender the sender
   *  @return the recipients */
  def recipients(sender: UserAlias): Seq[UserAlias] = access.recipients(sender)

  /** The groups a sender may address, in name order.
   *  @param sender the sender
   *  @return the groups' names */
  def groups(sender: UserAlias): Seq[UserAlias] = access.groups(sender)

/** A [[Directory]] over fixed users and groups, as loaded from the configuration.
 *  @param users  the users; aliases and identities are unique, which the configuration checks
 *  @param groups the groups; their names are unique, among the users' aliases too */
final class StaticDirectory(val users: Seq[User], val groups: Seq[Group] = Nil) extends Directory:

  private val byAlias    = users.map(u => u.alias -> u).toMap
  private val byIdentity = users.flatMap(u => u.channels.map(_ -> u.alias)).toMap
  private val byName     = groups.map(g => g.name -> g).toMap

  def user(alias: UserAlias): Option[User] = byAlias.get(alias)

  def group(name: UserAlias): Option[Group] = byName.get(name)

  def identify(identity: ChannelIdentity): Option[UserAlias] = byIdentity.get(identity)
