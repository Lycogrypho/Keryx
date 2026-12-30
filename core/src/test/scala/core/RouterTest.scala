package it.grypho.scala.keryx
package core

import org.scalatest.flatspec.AnyFlatSpec

/** F_0006: the router resolves senders and recipients and picks the channel order (DN1, DN5, DN6). */
class RouterTest extends AnyFlatSpec:

  private def alias(s: String): UserAlias = UserAlias.parse(s).fold(e => fail(e), identity)

  private val ownerTelegram = ChannelIdentity(ChannelKind.Telegram, "1001")
  private val ownerMcp      = ChannelIdentity(ChannelKind.Mcp, "owner")
  private val owner = User(alias("owner"), List(ownerTelegram, ownerMcp))
  private val agent = User(alias("agent"), List(ChannelIdentity(ChannelKind.Mcp, "agent")))
  private val muted = User(alias("muted"), List(ChannelIdentity(ChannelKind.Mcp, "muted")))

  private val team  = Group(alias("team"), Seq(owner.alias, agent.alias, muted.alias))
  private val solo  = Group(alias("solo"), Seq(owner.alias))

  private val directory = StaticDirectory(Seq(owner, agent, muted), Seq(team, solo))
  private val access = AccessPolicy.build(directory.users.map(_.alias),
      Map(muted.alias -> Nil, agent.alias -> List(AccessEntry.Named(owner.alias))), List(AccessEntry.Everyone),
      directory.groups)
    .fold(es => fail(es.mkString), identity)
  private val router = Router(directory, access)

  "the directory" should "identify a sender by its channel identity, and nobody by a stranger's" in {
    assert(directory.identify(ownerTelegram).contains(owner.alias))
    assert(directory.identify(ChannelIdentity(ChannelKind.Telegram, "666")).isEmpty)
  }

  "the router" should "route to the recipient's channels in its order of preference" in {
    val route = router.route(agent.alias, "owner", None)
    assert(route == Right(Route(owner.alias, List(Destination(owner, List(ownerTelegram, ownerMcp))))))
  }

  it should "keep only the asked channel when the sender names one" in {
    assert(router.route(agent.alias, "OWNER", Some(ChannelKind.Mcp)).map(_.destinations.map(_.channels)) ==
      Right(List(List(ownerMcp))))
  }

  it should "say a channel is unavailable when the recipient has none of that kind" in {
    assert(router.route(owner.alias, "agent", Some(ChannelKind.Telegram)) ==
      Left(RouteError.ChannelUnavailable(ChannelKind.Telegram)))
  }

  it should "give one error for an unknown, a forbidden and a malformed recipient" in {
    val unknown   = router.route(agent.alias, "ghost", None)
    val forbidden = router.route(agent.alias, "muted", None)
    val malformed = router.route(agent.alias, "not an alias!", None)
    assert(unknown == Left(RouteError.UnknownRecipient))
    assert(forbidden == unknown)
    assert(malformed == unknown)
    assert(RouteError.UnknownRecipient.message == RouteError.UnknownRecipientText)
  }

  it should "refuse a sender with an empty list" in {
    assert(router.route(muted.alias, "owner", None) == Left(RouteError.UnknownRecipient))
  }

  "a group" should "be routed to every member except the sender" in {
    val route = router.route(owner.alias, "TEAM", None)
    assert(route.map(_.to) == Right(team.name))
    assert(route.map(_.destinations.map(_.recipient)) == Right(List(agent, muted)))
  }

  it should "give the uniform error to a sender that may not address it" in {
    assert(router.route(agent.alias, "team", None) == Left(RouteError.UnknownRecipient))
  }

  it should "be refused over a channel some member lacks, without naming the member" in {
    assert(router.route(owner.alias, "team", Some(ChannelKind.Mcp)).isRight)
    val refused = router.route(owner.alias, "team", Some(ChannelKind.Telegram))
    assert(refused == Left(RouteError.MemberWithoutChannel(ChannelKind.Telegram)))
    assert(refused.left.exists(e => !e.message.contains("agent") && !e.message.contains("muted")))
  }

  it should "be refused when the sender is its only member" in {
    assert(router.route(owner.alias, "solo", None) == Left(RouteError.NobodyElse))
  }

  it should "be listed apart from the users" in {
    assert(router.groups(owner.alias) == Seq(solo.name, team.name))
    assert(router.groups(agent.alias).isEmpty)
    assert(router.recipients(owner.alias) == Seq(agent.alias, muted.alias, owner.alias))
  }

  "a static directory" should "find users by alias and by identity" in {
    assert(directory.user(alias("agent")).contains(agent))
    assert(directory.identify(ownerMcp).contains(owner.alias))
    assert(directory.user(alias("ghost")).isEmpty)
  }
