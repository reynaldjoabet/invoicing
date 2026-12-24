package invoicing.db

import cats.effect.Concurrent
import cats.syntax.all.*

import io.github.iltotore.iron.*
import io.github.iltotore.iron.constraint.all.*
// _root_: iron has a package called skunk too.
import _root_.skunk.data.Completion

/**
  * The most rows one page may have.
  */
type PageSize = PageSize.T
object PageSize extends RefinedSubtype[Int, Interval.Closed[1, 200]] {
  val Default: PageSize = PageSize(100)
}

/**
  * One page of a list, newest first. `before` is the last id of the previous page: the database
  * starts reading there instead of counting past the earlier rows.
  */
final case class Page[Id](before: Option[Id], size: PageSize)

object Page {
  def first[Id]: Page[Id] = Page(None, PageSize.Default)
}

/**
  * An update by key changed another number of rows than one: a bug, not something a caller can fix.
  */
final case class UnexpectedRowCount(completion: Completion)
    extends RuntimeException(s"expected one changed row, got $completion")

/**
  * Call it inside the update's transaction, so that a wrong count rolls back.
  */
private[db] def expectOneRow[F[_]: Concurrent](completion: Completion): F[Unit] =
  completion match {
    case Completion.Update(1) => Concurrent[F].unit
    case other                => UnexpectedRowCount(other).raiseError[F, Unit]
  }
