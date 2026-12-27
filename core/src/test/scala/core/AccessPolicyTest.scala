package it.grypho.scala.keryx
package core

import org.scalatest.flatspec.AnyFlatSpec

/** F_0006: per-sender access lists with a default list (DN5). */
class AccessPolicyTest extends AnyFlatSpec:

  private def alias(s: String): UserAlias = UserAlias.parse(s).fold(e => fail(e), identity)

  private val owner = alias("owner")
  private val agent = alias("agent")
  private val bot   = alias("bot")
  private val all   = Seq(owner, agent, bot)

  private def policy(lists: Map[UserAlias, List[AccessEntry]], default: List[AccessEntry]): AccessPolicy =
    AccessPolicy.build(all, lists, default).fold(es => fail(es.mkString("; ")), identity)

  "a default list of '*'" should "let every user write to every user" in {
    val p = policy(Map.empty, List(AccessEntry.Everyone))
    for s <- all; r <- all do assert(p.mayWrite(s, r), s"$s -> $r")
  }

  "an empty default list" should "let a sender without its own list write to nobody" in {
    val p = policy(Map(owner -> List(AccessEntry.Everyone)), Nil)
    assert(all.forall(p.mayWrite(owner, _)))
    assert(all.forall(r => !p.mayWrite(agent, r)))
  }

  "a sender's own list" should "replace the default list, not add to it" in {
    val p = policy(Map(agent -> List(AccessEntry.User(owner))), List(AccessEntry.Everyone))
    assert(p.mayWrite(agent, owner))
    assert(!p.mayWrite(agent, bot))
    assert(p.mayWrite(bot, agent))
  }

  "a stranger" should "be allowed nothing and reach nobody" in {
    val p        = policy(Map.empty, List(AccessEntry.Everyone))
    val stranger = alias("stranger")
    assert(!p.mayWrite(stranger, owner))
    assert(!p.mayWrite(owner, stranger))
  }

  "the recipients of a sender" should "be its expanded list, sorted" in {
    val p = policy(Map(agent -> List(AccessEntry.User(owner), AccessEntry.User(bot))), Nil)
    assert(p.recipients(agent).map(_.value) == Seq("bot", "owner"))
    assert(p.recipients(owner).isEmpty)
  }

  "building a policy" should "refuse a list naming an unknown user, and a list of an unknown sender" in {
    val ghost  = alias("ghost")
    val result = AccessPolicy.build(all, Map(agent -> List(AccessEntry.User(ghost)), ghost -> Nil), Nil)
    assert(result.left.toOption.exists(_.size == 2), result)
  }

  it should "refuse an unknown user in the default list" in {
    assert(AccessPolicy.build(all, Map.empty, List(AccessEntry.User(alias("ghost")))).isLeft)
  }

  "the matrix" should "print one line per sender, in alias order" in {
    val p = policy(Map(agent -> List(AccessEntry.User(owner))), List(AccessEntry.Everyone))
    assert(p.describe == Seq("agent -> owner", "bot -> agent, bot, owner", "owner -> agent, bot, owner"))
  }

  "an access entry" should "parse '*' and an alias, and refuse anything else" in {
    assert(AccessEntry.parse("*") == Right(AccessEntry.Everyone))
    assert(AccessEntry.parse("Owner") == Right(AccessEntry.User(owner)))
    assert(AccessEntry.parse("a b").isLeft)
  }
