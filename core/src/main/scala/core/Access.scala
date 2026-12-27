package it.grypho.scala.keryx
package core

/** One entry of an access list (DN5). Group entries come with F_0037. */
enum AccessEntry:
  /** Every configured user, written `*`. */
  case Everyone
  /** One user.
   *  @param alias the user's alias */
  case User(alias: UserAlias)

/** Reads [[AccessEntry]] values. */
object AccessEntry:

  /** An entry from its text form: `*` or an alias.
   *  @param text the entry as written
   *  @return the entry, or why the text is not one */
  def parse(text: String): Either[String, AccessEntry] =
    val trimmed = text.trim
    if trimmed == "*" then Right(Everyone) else UserAlias.parse(trimmed).map(User(_))

/** Who may write to whom: per-sender lists, with a default list for senders without their own
 *  (DN5). The lists are expanded into a sender × recipient matrix once, at build time, so a check is
 *  a map lookup.
 *  @param matrix each configured sender with the recipients it may write to */
final class AccessPolicy private (matrix: Map[UserAlias, Set[UserAlias]]):

  /** Whether a sender may write to a recipient. A stranger may write to nobody and be reached by
   *  nobody.
   *  @param sender    the sender
   *  @param recipient the recipient
   *  @return `true` if allowed */
  def mayWrite(sender: UserAlias, recipient: UserAlias): Boolean =
    matrix.get(sender).exists(_.contains(recipient))

  /** The recipients a sender may write to, in alias order: what `/who` and `recipients()` show.
   *  @param sender the sender
   *  @return the recipients */
  def recipients(sender: UserAlias): Seq[UserAlias] =
    matrix.getOrElse(sender, Set.empty).toSeq.sortBy(_.value)

  /** The effective matrix, one line per sender in alias order, e.g. `agent -> owner`; what
   *  `--check-config` prints (DN13). */
  def describe: Seq[String] =
    matrix.toSeq.sortBy(_._1.value).map { (sender, recipients) =>
      val names = recipients.toSeq.map(_.value).sorted
      s"${sender.value} -> ${if names.isEmpty then "(nobody)" else names.mkString(", ")}"
    }

/** Builds [[AccessPolicy]] values. */
object AccessPolicy:

  /** The policy of these lists, checked against the configured users.
   *  @param users   every configured user
   *  @param lists   the senders' own lists
   *  @param default the list of a sender without its own
   *  @return the policy, or every error found: a list of an unknown sender, an entry naming an
   *          unknown user */
  def build(users: Seq[UserAlias], lists: Map[UserAlias, List[AccessEntry]],
            default: List[AccessEntry]): Either[List[String], AccessPolicy] =
    val known = users.toSet
    def unknownIn(where: String, entries: List[AccessEntry]): List[String] =
      entries.collect { case AccessEntry.User(a) if !known(a) => s"$where names an unknown user '${a.value}'" }
    val errors =
      lists.keys.filterNot(known).map(s => s"there is an access list for an unknown user '${s.value}'").toList.sorted ++
        lists.toList.sortBy(_._1.value).flatMap((s, es) => unknownIn(s"the access list of '${s.value}'", es)) ++
        unknownIn("the default access list", default)
    def expand(entries: List[AccessEntry]): Set[UserAlias] =
      if entries.contains(AccessEntry.Everyone) then known
      else entries.collect { case AccessEntry.User(a) if known(a) => a }.toSet
    if errors.nonEmpty then Left(errors)
    else Right(AccessPolicy(users.map(u => u -> expand(lists.getOrElse(u, default))).toMap))
