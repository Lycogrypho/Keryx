package it.grypho.scala.keryx
package core

/** One entry of an access list (DN5). */
enum AccessEntry:
  /** Every configured user and group, written `*`. */
  case Everyone
  /** One user, or one group: the group itself and each of its members.
   *  @param name the user's alias or the group's name */
  case Named(name: UserAlias)

/** Reads [[AccessEntry]] values. */
object AccessEntry:

  /** An entry from its text form: `*`, an alias or a group's name.
   *  @param text the entry as written
   *  @return the entry, or why the text is not one */
  def parse(text: String): Either[String, AccessEntry] =
    val trimmed = text.trim
    if trimmed == "*" then Right(Everyone) else UserAlias.parse(trimmed).map(Named(_))

/** Who may write to whom: per-sender lists, with a default list for senders without their own
 *  (DN5). The lists are expanded into a sender × recipient matrix once, at build time, so a check is
 *  a map lookup.
 *  @param matrix    each configured sender with the recipients it may write to
 *  @param groupsFor each configured sender with the groups it may address */
final class AccessPolicy private (matrix: Map[UserAlias, Set[UserAlias]], groupsFor: Map[UserAlias, Set[UserAlias]]):

  /** Whether a sender may write to a recipient. A stranger may write to nobody and be reached by
   *  nobody.
   *  @param sender    the sender
   *  @param recipient the recipient
   *  @return `true` if allowed */
  def mayWrite(sender: UserAlias, recipient: UserAlias): Boolean =
    matrix.get(sender).exists(_.contains(recipient))

  /** Whether a sender may address a group: its list has the group or `*`. Being allowed to write to
   *  every member is not enough.
   *  @param sender the sender
   *  @param group  the group's name
   *  @return `true` if allowed */
  def mayAddress(sender: UserAlias, group: UserAlias): Boolean =
    groupsFor.get(sender).exists(_.contains(group))

  /** The recipients a sender may write to, in alias order: what `/who` and `recipients()` show.
   *  @param sender the sender
   *  @return the recipients */
  def recipients(sender: UserAlias): Seq[UserAlias] =
    matrix.getOrElse(sender, Set.empty).toSeq.sortBy(_.value)

  /** The groups a sender may address, in name order.
   *  @param sender the sender
   *  @return the groups' names */
  def groups(sender: UserAlias): Seq[UserAlias] =
    groupsFor.getOrElse(sender, Set.empty).toSeq.sortBy(_.value)

  /** The effective matrix, one line per sender in alias order, e.g. `agent -> owner; groups: team`;
   *  what `--check-config` prints (DN13). */
  def describe: Seq[String] =
    matrix.keys.toSeq.sortBy(_.value).map { sender =>
      val names  = recipients(sender).map(_.value)
      val groups = this.groups(sender).map(_.value)
      s"${sender.value} -> ${if names.isEmpty then "(nobody)" else names.mkString(", ")}" +
        (if groups.isEmpty then "" else s"; groups: ${groups.mkString(", ")}")
    }

/** Builds [[AccessPolicy]] values. */
object AccessPolicy:

  /** The policy of these lists, checked against the configured users and groups.
   *  @param users   every configured user
   *  @param lists   the senders' own lists
   *  @param default the list of a sender without its own
   *  @param groups  every configured group; its name is no user's alias
   *  @return the policy, or every error found: a list of an unknown sender, an entry naming an
   *          unknown user or group */
  def build(users: Seq[UserAlias], lists: Map[UserAlias, List[AccessEntry]], default: List[AccessEntry],
            groups: Seq[Group] = Nil): Either[List[String], AccessPolicy] =
    val known   = users.toSet
    val members = groups.map(g => g.name -> g.members.toSet).toMap
    def unknownIn(where: String, entries: List[AccessEntry]): List[String] =
      entries.collect { case AccessEntry.Named(a) if !known(a) && !members.contains(a) =>
        s"$where names an unknown user or group '${a.value}'" }
    val errors =
      lists.keys.filterNot(known).map(s => s"there is an access list for an unknown user '${s.value}'").toList.sorted ++
        lists.toList.sortBy(_._1.value).flatMap((s, es) => unknownIn(s"the access list of '${s.value}'", es)) ++
        unknownIn("the default access list", default)
    def expand(entries: List[AccessEntry]): Set[UserAlias] =
      if entries.contains(AccessEntry.Everyone) then known
      else entries.collect { case AccessEntry.Named(a) => members.getOrElse(a, Set(a)) }.flatten.toSet
    def groupsIn(entries: List[AccessEntry]): Set[UserAlias] =
      if entries.contains(AccessEntry.Everyone) then members.keySet
      else entries.collect { case AccessEntry.Named(a) if members.contains(a) => a }.toSet
    if errors.nonEmpty then Left(errors)
    else
      val listOf = users.map(u => u -> lists.getOrElse(u, default)).toMap
      Right(AccessPolicy(listOf.map((u, es) => u -> expand(es)), listOf.map((u, es) => u -> groupsIn(es))))
