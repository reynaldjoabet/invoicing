package invoicing.service

import java.time.temporal.ChronoUnit
import java.time.LocalDate

import cats.effect.*
import cats.syntax.all.*

import invoicing.db.*
import invoicing.domain.*

/**
  * Background job that issues invoices for recurring services on their due date. Runs once a day.
  * Picks every active recurring service tied to a signed agreement and emits an invoice if the
  * configured interval has elapsed since the last invoice for that (biller, payer, service).
  *
  * Idempotent: re-running on the same day is a no-op because the previous invoice's `created_at`
  * falls within the lookback window.
  */
trait RecurringInvoiceJob[F[_]] {
  def runOnce(asOf: LocalDate): F[RecurringInvoiceJob.Summary]
}

object RecurringInvoiceJob {

  final case class Summary(generated: Int, skipped: Int)

  private val OneUnit: LineQty = LineQty.assume(BigDecimal(1))

  def make[F[_]: Concurrent](
      agreements: Agreements[F],
      services: Services[F],
      invoicing: InvoicingService[F],
      // Production injects an Invoices repo to check 'last invoice for service'.
      // Sketched here as a lookup function so the trait stays narrow.
      lastInvoiceFor: (BusinessId, BusinessId, ServiceId) => F[Option[LocalDate]]
  ): RecurringInvoiceJob[F] = new RecurringInvoiceJob[F] {

    def runOnce(asOf: LocalDate): F[Summary] =
      for {
        pairs <- fs2.Stream
                   .unfoldLoopEval(Page.first[AgreementId])(signedPage)
                   .flatMap(fs2.Stream.emits)
                   .compile
                   .toList
        summary <- pairs.foldM(Summary(0, 0)) { case (acc, (agr, svc)) =>
                     (svc.kind, svc.interval) match {
                       case (ServiceKind.Recurring, Some(interval)) =>
                         lastInvoiceFor(agr.billerId, agr.payerId, svc.id).flatMap { last =>
                           if (isDue(last, asOf, interval))
                             issueOne(agr, svc, asOf).map {
                               case Right(_) => acc.copy(generated = acc.generated + 1)
                               case Left(_)  => acc.copy(skipped = acc.skipped + 1)
                             }
                           else
                             Concurrent[F].pure(acc.copy(skipped = acc.skipped + 1))
                         }
                       case _ => Concurrent[F].pure(acc)
                     }
                   }
      } yield summary

    /**
      * One page of signed agreements, each with its services, and the page after it.
      */
    private def signedPage(
        page: Page[AgreementId]
    ): F[(List[(Agreement, Service)], Option[Page[AgreementId]])] =
      for {
        signed <- agreements.listSigned(page)
        found  <- services.findAll(signed.flatMap(_.serviceIds).distinct)
        byId    = found.map(svc => (svc.id.value, svc)).toMap
        pairs   = signed.flatMap(a => a.serviceIds.flatMap(id => byId.get(id.value)).map((a, _)))
        next    =
          Option.when(signed.size == page.size)(page.copy(before = signed.lastOption.map(_.id)))
      } yield (pairs, next)

    private def issueOne(
        agr: Agreement,
        svc: Service,
        asOf: LocalDate
    ): F[Either[InvoicingService.Error, Invoice]] = {
      val line = InvoicingService.LineInput(
        serviceId = Some(svc.id),
        description = svc.title,
        quantity = OneUnit,
        unitPriceMinor = svc.unitPriceMinor,
        taxBps = svc.taxBps
      )
      invoicing.issue(
        billerId = agr.billerId,
        payerId = agr.payerId,
        agreementId = Some(agr.id),
        currency = svc.currency,
        lines = List(line),
        issuedOn = asOf,
        dueOn = asOf.plusDays(14),
        deliveryMode = InvoiceDeliveryMode.Auto,
        notes = None
      )
    }
  }

  /**
    * Returns true when `last` is far enough in the past that another invoice is due.
    */
  def isDue(last: Option[LocalDate], today: LocalDate, interval: RecurringInterval): Boolean = {
    val daysSince = last.fold(Long.MaxValue)(d => ChronoUnit.DAYS.between(d, today))
    val threshold = interval match {
      case RecurringInterval.Weekly    => 7L
      case RecurringInterval.Monthly   => 28L
      case RecurringInterval.Quarterly => 90L
      case RecurringInterval.Annual    => 365L
    }
    daysSince >= threshold
  }

}
