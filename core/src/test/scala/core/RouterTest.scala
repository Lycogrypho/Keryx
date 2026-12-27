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

  private val directory = StaticDirectory(Seq(owner, agent, muted))
  private val access = AccessPolicy.build(directory.users.map(_.alias),
      Map(muted.alias -> Nil, agent.alias -> List(AccessEntry.User(owner.alias))), List(AccessEntry.Everyone))
    .fold(es => fail(es.mkString), identity)
  private val router = Router(directory, access)

  "the router" should "identify a sender by its channel identity" in {
    assert(router.sender(ownerTelegram).map(_.alias).contains(owner.alias))
    assert(router.sender(ChannelIdentity(ChannelKind.Telegram, "666")).isEmpty)
  }

  it should "route to the recipient's channels in its order of preference" in {
    val route = router.route(agent.alias, "owner", None)
    assert(route.map(_.channels) == Right(List(ownerTelegram, ownerMcp)))
    assert(route.map(_.recipient) == Right(owner))
  }

  it should "keep only the asked channel when the sender names one" in {
    assert(router.route(agent.alias, "OWNER", Some(ChannelKind.Mcp)).map(_.channels) == Right(List(ownerMcp)))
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

  "a static directory" should "find users by alias and by identity" in {
    assert(directory.user(alias("agent")).contains(agent))
    assert(directory.identify(ownerMcp).contains(owner.alias))
    assert(directory.user(alias("ghost")).isEmpty)
  }
