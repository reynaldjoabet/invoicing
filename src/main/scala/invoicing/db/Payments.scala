package invoicing.db

import java.time.{Duration, Instant, OffsetDateTime, ZoneOffset}

import cats.effect.*
import cats.syntax.all.*

import invoicing.domain.*
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

trait Payments[F[_]] {

  /**
    * Stores a new payment before any money moves. At most one payment per invoice is open at a
    * time, so two requests at once can't both charge the payer.
    *
    * When an earlier payment from the same account never got a result, returns that one instead of
    * `p`: its transfer must be repeated under the same key, not started anew.
    */
  def start(p: Payment, payerId: BusinessId): F[Either[Payments.StartRefused, Payment]]

  /**
    * Records the rail's answer. A captured payment settles its invoice in the same transaction. If
    * a repeated transfer has recorded a result already, returns the payment as it is.
    */
  def complete(
      p: Payment,
      status: PaymentStatus,
      railRef: Option[String],
      failure: Option[String],
      at: Instant
  ): F[Payment]

  /**
    * Notes why there is no answer from the rail. The payment stays open.
    */
  def noteUnknown(p: Payment, reason: String): F[Unit]

  def find(id: PaymentId): F[Option[Payment]]

  /**
    * The invoice's payments, oldest first, if `payerId` is its payer.
    */
  def listFor(invoiceId: InvoiceId, payerId: BusinessId): F[List[Payment]]

}

object Payments {

  enum StartRefused derives CanEqual {

    /**
      * There is no such invoice, or it belongs to another payer.
      */
    case InvoiceNotFound

    /**
      * The invoice isn't waiting for money: a draft, paid or cancelled.
      */
    case NotPayable

    /**
      * Another payment for this invoice has started and isn't finished.
      */
    case AlreadyInProgress

  }

  import Codecs.{
    businessId as businessIdC,
    invoiceId as invoiceIdC,
    invoiceStatus as invoiceStatusC,
    payment as paymentC,
    paymentId as paymentIdC,
    paymentStatus as statusC
  }

  // payments.failure_reason is varchar(512); a longer text would fail the whole update.
  private inline val FailureReasonLength = 512

  // Before this a transfer is probably still running.
  private val RepeatAfter = Duration.ofMinutes(1)

  // Providers forget an idempotency key after 24 hours, and would then move the money again.
  private val RepeatBefore = Duration.ofHours(23)

  private def repeatable(open: Payment, wanted: Payment): Boolean = {
    val age = Duration.between(open.initiatedAt, wanted.initiatedAt)
    open.status == PaymentStatus.Initiated && open.bankAccountId == wanted.bankAccountId &&
    age.compareTo(RepeatAfter) >= 0 && age.compareTo(RepeatBefore) < 0
  }

  def make[F[_]: Concurrent](pool: Resource[F, Session[F]]): Payments[F] = new Payments[F] {

    def start(p: Payment, payerId: BusinessId): F[Either[StartRefused, Payment]] =
      pool.use { s =>
        s.transaction.surround {
          s.option(Q.lockInvoice)((p.invoiceId, payerId)).flatMap {
            case None                            => refuse(StartRefused.InvoiceNotFound)
            case Some(status) if !status.payable => refuse(StartRefused.NotPayable)
            case Some(_)                         =>
              s.option(Q.openPayment)(p.invoiceId).flatMap {
                case None                              => s.unique(Q.insert)(p).map(Right(_))
                case Some(open) if repeatable(open, p) => Concurrent[F].pure(Right(open))
                case Some(_)                           => refuse(StartRefused.AlreadyInProgress)
              }
          }
        }
      }

    private def refuse(reason: StartRefused): F[Either[StartRefused, Payment]] =
      Concurrent[F].pure(Left(reason))

    def complete(
        p: Payment,
        status: PaymentStatus,
        railRef: Option[String],
        failure: Option[String],
        at: Instant
    ): F[Payment] = {
      val when = at.atOffset(ZoneOffset.UTC)
      pool.use { s =>
        s.transaction.surround {
          for {
            // Same order as `start` and `Invoices.cancel`: the invoice first, then its payments.
            _        <- s.unique(Q.lockInvoiceById)(p.invoiceId)
            recorded <- s.option(Q.complete)(
                          (status, railRef, failure.map(_.take(FailureReasonLength)), when, p.id)
                        )
            saved <- recorded match {
                       case None    => s.unique(Q.byId)(p.id)
                       case Some(r) =>
                         Concurrent[F]
                           .whenA(status == PaymentStatus.Captured)(
                             s.execute(Q.markPaid)((when, p.invoiceId)).flatMap(expectOneRow[F])
                           )
                           .as(r)
                     }
          } yield saved
        }
      }
    }

    // No row changes when a repeated transfer has recorded the result meanwhile, which is fine.
    def noteUnknown(p: Payment, reason: String): F[Unit] =
      pool.use(_.execute(Q.noteUnknown)((reason.take(FailureReasonLength), p.id))).void

    def find(id: PaymentId): F[Option[Payment]] =
      pool.use(_.option(Q.byId)(id))

    def listFor(invoiceId: InvoiceId, payerId: BusinessId): F[List[Payment]] =
      pool.use(_.execute(Q.listFor)((invoiceId, payerId)))
  }

  /**
    * Is money for this invoice possibly on its way? Read it with the invoice's row locked.
    */
  private[db] val hasOpenPayment: Query[InvoiceId, Boolean] =
    sql"""SELECT EXISTS (SELECT 1 FROM payments
                         WHERE invoice_id = $invoiceIdC AND status IN ('initiated','authorised'))"""
      .query(bool)

  private object Q {

    private val columns: Fragment[Void] =
      sql"""id, invoice_id, bank_account_id, amount_minor, currency,
            fx_rate_applied, status, rail_ref, failure_reason, initiated_at, completed_at"""

    val lockInvoice: Query[(InvoiceId, BusinessId), InvoiceStatus] =
      sql"""SELECT status FROM invoices WHERE id = $invoiceIdC AND payer_id = $businessIdC
            FOR NO KEY UPDATE""".query(invoiceStatusC)

    val lockInvoiceById: Query[InvoiceId, InvoiceStatus] =
      sql"SELECT status FROM invoices WHERE id = $invoiceIdC FOR NO KEY UPDATE".query(
        invoiceStatusC
      )

    val insert: Query[Payment, Payment] =
      sql"INSERT INTO payments ($columns) VALUES ${paymentC.values} RETURNING $columns".query(
        paymentC
      )

    val openPayment: Query[InvoiceId, Payment] =
      sql"""SELECT $columns FROM payments
            WHERE invoice_id = $invoiceIdC AND status IN ('initiated','authorised')
            ORDER BY initiated_at, id LIMIT 1""".query(paymentC)

    val noteUnknown: Command[(String, PaymentId)] =
      sql"""UPDATE payments SET failure_reason = ${varchar(512)}
            WHERE id = $paymentIdC AND status = 'initiated'""".command

    val byId: Query[PaymentId, Payment] =
      sql"SELECT $columns FROM payments WHERE id = $paymentIdC".query(paymentC)

    val listFor: Query[(InvoiceId, BusinessId), Payment] =
      sql"""SELECT $columns FROM payments
            WHERE invoice_id = $invoiceIdC
              AND EXISTS (SELECT 1 FROM invoices i
                          WHERE i.id = payments.invoice_id AND i.payer_id = $businessIdC)
            ORDER BY initiated_at, id LIMIT 200""".query(paymentC)

    val complete: Query[
      (PaymentStatus, Option[String], Option[String], OffsetDateTime, PaymentId),
      Payment
    ] =
      sql"""UPDATE payments
            SET status = $statusC, rail_ref = ${varchar(128).opt},
                failure_reason = ${varchar(512).opt}, completed_at = $timestamptz
            WHERE id = $paymentIdC AND status = 'initiated'
            RETURNING $columns""".query(paymentC)

    val markPaid: Command[(OffsetDateTime, InvoiceId)] =
      sql"""UPDATE invoices SET status = 'paid', paid_at = $timestamptz
            WHERE id = $invoiceIdC AND status IN ('sent','overdue','partially_paid')""".command

  }

}
