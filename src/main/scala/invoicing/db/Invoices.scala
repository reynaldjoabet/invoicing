package invoicing.db

import java.time.{Instant, OffsetDateTime, ZoneOffset}

import cats.effect.*
import cats.syntax.all.*

import invoicing.domain.*
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

trait Invoices[F[_]] {

  /**
    * Takes the biller's next invoice number and stores the invoice built from it, in one
    * transaction: a failed insert gives the number back, so numbers have no gaps.
    */
  def issue(billerId: BusinessId)(
      build: InvoiceNumber => (Invoice, List[InvoiceLine])
  ): F[Invoice]

  def find(id: InvoiceId): F[Option[Invoice]]
  def linesFor(invoiceId: InvoiceId): F[List[InvoiceLine]]

  /**
    * Newest first.
    */
  def listForBiller(billerId: BusinessId, page: Page[InvoiceId]): F[List[Invoice]]

  /**
    * Newest first.
    */
  def listForPayer(payerId: BusinessId, page: Page[InvoiceId]): F[List[Invoice]]

  /**
    * Sends the biller's own draft.
    */
  def markSent(
      id: InvoiceId,
      billerId: BusinessId,
      at: Instant
  ): F[Either[Invoices.ChangeRefused, Invoice]]

  /**
    * Cancels the biller's own invoice, unless it is settled or a payment for it is under way.
    */
  def cancel(id: InvoiceId, billerId: BusinessId): F[Either[Invoices.ChangeRefused, Unit]]

}

object Invoices {

  enum ChangeRefused derives CanEqual {

    /**
      * There is no such invoice, or it belongs to another biller.
      */
    case NotFound

    /**
      * The invoice's status doesn't allow the change.
      */
    case WrongStatus

  }

  import Codecs.{
    businessId as businessIdC,
    invoice as invoiceC,
    invoiceId as invoiceIdC,
    invoiceLine as lineC,
    invoiceStatus as statusC
  }

  // A statement takes at most 32,767 parameters and a line has 10.
  private inline val LinesPerInsert = 1000

  def make[F[_]: Concurrent](pool: Resource[F, Session[F]]): Invoices[F] = new Invoices[F] {

    def issue(billerId: BusinessId)(
        build: InvoiceNumber => (Invoice, List[InvoiceLine])
    ): F[Invoice] =
      pool.use { s =>
        s.transaction.surround {
          for {
            seq    <- s.unique(Q.bumpCounter)(billerId)
            number <- Concurrent[F].fromEither(
                        InvoiceNumber.either(f"INV-$seq%06d").leftMap(IllegalStateException(_))
                      )
            (inv, lines) = build(number)
            saved       <- s.unique(Q.insertInv)(inv)
            _           <- lines.grouped(LinesPerInsert).toList.traverse_ { chunk =>
                   s.execute(Q.insertLines(chunk.size))(chunk)
                 }
          } yield saved
        }
      }

    def find(id: InvoiceId): F[Option[Invoice]] =
      pool.use(_.option(Q.byId)(id))

    def linesFor(invoiceId: InvoiceId): F[List[InvoiceLine]] =
      pool.use(_.execute(Q.linesFor)(invoiceId))

    def listForBiller(billerId: BusinessId, page: Page[InvoiceId]): F[List[Invoice]] =
      pool.use { s =>
        page.before match {
          case None         => s.execute(Q.byBillerFirst)((billerId, page.size))
          case Some(before) => s.execute(Q.byBillerNext)((billerId, before, page.size))
        }
      }

    def listForPayer(payerId: BusinessId, page: Page[InvoiceId]): F[List[Invoice]] =
      pool.use { s =>
        page.before match {
          case None         => s.execute(Q.byPayerFirst)((payerId, page.size))
          case Some(before) => s.execute(Q.byPayerNext)((payerId, before, page.size))
        }
      }

    def markSent(
        id: InvoiceId,
        billerId: BusinessId,
        at: Instant
    ): F[Either[ChangeRefused, Invoice]] =
      pool.use { s =>
        s.option(Q.markSent)((at.atOffset(ZoneOffset.UTC), id, billerId)).flatMap {
          case Some(sent) => Concurrent[F].pure(Right(sent))
          case None       =>
            s.option(Q.statusOfOwn)((id, billerId))
              .map(found =>
                Left(found.fold(ChangeRefused.NotFound)(_ => ChangeRefused.WrongStatus))
              )
        }
      }

    def cancel(id: InvoiceId, billerId: BusinessId): F[Either[ChangeRefused, Unit]] =
      pool.use { s =>
        s.transaction.surround {
          // The lock comes first, in a statement of its own: only a statement that starts after
          // the lock was granted sees a payment that Payments.start has just stored.
          s.option(Q.lockOwn)((id, billerId)).flatMap {
            case None         => Concurrent[F].pure(Left(ChangeRefused.NotFound))
            case Some(status) =>
              s.unique(Payments.hasOpenPayment)(id).flatMap { open =>
                if (open || !cancellable(status))
                  Concurrent[F].pure(Left(ChangeRefused.WrongStatus))
                else
                  s.execute(Q.setStatus)((InvoiceStatus.Cancelled, id))
                    .flatMap(expectOneRow[F])
                    .as(Right(()))
              }
          }
        }
      }
  }

  private def cancellable(status: InvoiceStatus): Boolean = status match {
    case InvoiceStatus.Draft | InvoiceStatus.Sent | InvoiceStatus.Overdue           => true
    case InvoiceStatus.Paid | InvoiceStatus.PartiallyPaid | InvoiceStatus.Cancelled => false
  }

  private object Q {

    private val columns: Fragment[Void] =
      sql"""id, number, biller_id, payer_id, agreement_id, currency,
            net_minor, tax_minor, total_minor, issued_on, due_on,
            status, delivery_mode, notes, created_at, sent_at, paid_at"""

    val insertInv: Query[Invoice, Invoice] =
      sql"INSERT INTO invoices ($columns) VALUES ${invoiceC.values} RETURNING $columns".query(
        invoiceC
      )

    def insertLines(count: Int): Command[List[InvoiceLine]] =
      sql"""INSERT INTO invoice_lines (id, invoice_id, service_id, description, quantity,
                                        unit_price_minor, tax_bps, net_minor, tax_minor, total_minor)
            VALUES ${lineC.values.list(count)}""".command

    val byId: Query[InvoiceId, Invoice] =
      sql"SELECT $columns FROM invoices WHERE id = $invoiceIdC".query(invoiceC)

    val linesFor: Query[InvoiceId, InvoiceLine] =
      sql"""SELECT id, invoice_id, service_id, description, quantity,
                   unit_price_minor, tax_bps, net_minor, tax_minor, total_minor
            FROM invoice_lines WHERE invoice_id = $invoiceIdC ORDER BY id""".query(lineC)

    // Not ordered by id alone: PostgreSQL then walks the primary key backwards and filters, which
    // reads the whole table for a business with few or old rows.
    val byBillerFirst: Query[(BusinessId, PageSize), Invoice] =
      sql"""SELECT $columns FROM invoices WHERE biller_id = $businessIdC
            ORDER BY created_at DESC, id DESC LIMIT ${Codecs.pageSize}""".query(invoiceC)

    val byBillerNext: Query[(BusinessId, InvoiceId, PageSize), Invoice] =
      sql"""SELECT $columns FROM invoices
            WHERE biller_id = $businessIdC
              AND (created_at, id) < (SELECT p.created_at, p.id FROM invoices p WHERE p.id = $invoiceIdC)
            ORDER BY created_at DESC, id DESC LIMIT ${Codecs.pageSize}""".query(invoiceC)

    val byPayerFirst: Query[(BusinessId, PageSize), Invoice] =
      sql"""SELECT $columns FROM invoices WHERE payer_id = $businessIdC
            ORDER BY created_at DESC, id DESC LIMIT ${Codecs.pageSize}""".query(invoiceC)

    val byPayerNext: Query[(BusinessId, InvoiceId, PageSize), Invoice] =
      sql"""SELECT $columns FROM invoices
            WHERE payer_id = $businessIdC
              AND (created_at, id) < (SELECT p.created_at, p.id FROM invoices p WHERE p.id = $invoiceIdC)
            ORDER BY created_at DESC, id DESC LIMIT ${Codecs.pageSize}""".query(invoiceC)

    val markSent: Query[(OffsetDateTime, InvoiceId, BusinessId), Invoice] =
      sql"""UPDATE invoices SET status = 'sent', sent_at = $timestamptz
            WHERE id = $invoiceIdC AND biller_id = $businessIdC AND status = 'draft'
            RETURNING $columns""".query(invoiceC)

    val statusOfOwn: Query[(InvoiceId, BusinessId), InvoiceStatus] =
      sql"SELECT status FROM invoices WHERE id = $invoiceIdC AND biller_id = $businessIdC".query(
        statusC
      )

    val lockOwn: Query[(InvoiceId, BusinessId), InvoiceStatus] =
      sql"""SELECT status FROM invoices WHERE id = $invoiceIdC AND biller_id = $businessIdC
            FOR NO KEY UPDATE""".query(statusC)

    val setStatus: Command[(InvoiceStatus, InvoiceId)] =
      sql"UPDATE invoices SET status = $statusC WHERE id = $invoiceIdC".command

    val bumpCounter: Query[BusinessId, Long] =
      sql"""INSERT INTO invoice_counters (biller_id, next_seq) VALUES ($businessIdC, 2)
            ON CONFLICT (biller_id) DO UPDATE SET next_seq = invoice_counters.next_seq + 1
            RETURNING next_seq - 1""".query(int8)

  }

}
