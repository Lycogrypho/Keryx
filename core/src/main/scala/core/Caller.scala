package it.grypho.scala.keryx
package core

/** What a token is good for, when it is not good for everything (DN4). Each operation needs one scope.
 *  @param name    the name used in the configuration
 *  @param refusal the answer to a caller whose token has the other scope */
enum TokenScope(val name: String, val refusal: String):
  /** Sending messages, and listing whom one may write to. */
  case Send extends TokenScope("send", "this token may only read the mailbox")
  /** Reading and acknowledging the mailbox. */
  case Read extends TokenScope("read", "this token may only send messages")

/** Finds a [[TokenScope]] by name. */
object TokenScope:

  /** The scope with this name, in any case.
   *  @param text the name as written
   *  @return the scope, or `None` for an unknown name */
  def parse(text: String): Option[TokenScope] =
    val lower = Ascii.lower(text)
    values.find(_.name == lower)

/** Who a token authenticates, and what the token is good for.
 *  @param user  the user
 *  @param scope the token's scope; without one, it is good for everything */
final case class Caller(user: UserAlias, scope: Option[TokenScope] = None):

  /** Checks that the token covers an operation.
   *  @param needed the operation's scope
   *  @return nothing, or why the operation is refused */
  def check(needed: TokenScope): Either[String, Unit] = Either.cond(scope.forall(_ == needed), (), needed.refusal)
