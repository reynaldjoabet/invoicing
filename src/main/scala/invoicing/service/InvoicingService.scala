package invoicing.service

import java.time.LocalDate

import cats.effect.*
import cats.syntax.all.*

import invoicing.db.*
import invoicing.domain.*
import invoicing.external.Notifications

/**
  * Issuing and sending invoices.
  *
  * `issue` builds an invoice from a list of (service, qty) pairs (or raw lines) applying tax per
  * line, computing header totals, and assigning a per-biller monotonically-increasing invoice
  * number. If `deliveryMode = Auto` the invoice is sent immediately and the notification is
  * dispatched.
  */
trait InvoicingService[F[_]] {

  def issue(
      billerId: BusinessId,
      payerId: BusinessId,
      agreementId: Option[AgreementId],
      currency: CurrencyCode,
      lines: List[InvoicingService.LineInput],
      issuedOn: LocalDate,
      dueOn: LocalDate,
      deliveryMode: InvoiceDeliveryMode,
      notes: Option[Body]
  ): F[Either[InvoicingService.Error, Invoice]]

  /**
    * The biller sends its own draft.
    */
  def send(
      invoiceId: InvoiceId,
      billerId: BusinessId
  ): F[Either[InvoicingService.Error, Invoice]]

  /**
    * The biller cancels its own invoice, unless it is settled or being paid.
    */
  def cancel(invoiceId: InvoiceId, billerId: BusinessId): F[Either[InvoicingService.Error, Unit]]

}

object InvoicingService {

  /**
    * A single line as posted by the biller.
    */
  final case class LineInput(
      serviceId: Option[ServiceId],
      description: Title,
      quantity: LineQty,
      unitPriceMinor: AmountMinor,
      taxBps: TaxBps
  )

  enum Error derives CanEqual {

    case BillerNotFound
    case PayerNotFound
    case KybNotApproved
    case NoLines
    case InvalidDueDate

    /**
      * A line or the total is less than one minor unit, or more than the database can hold.
      */
    case AmountOutOfRange

    /**
      * There is no such invoice, or it belongs to another biller.
      */
    case NotFound

    case AlreadySent

    /**
      * The invoice is paid, cancelled already, or a payment for it is under way.
      */
    case NotCancellable

  }

  def make[F[_]: Sync](
      businesses: Businesses[F],
      invoices: Invoices[F],
      notifications: Notifications[F],
      lookupContact: BusinessId => F[Option[Email]]
  ): InvoicingService[F] = new InvoicingService[F] {

    def issue(
        billerId: BusinessId,
        payerId: BusinessId,
        agreementId: Option[AgreementId],
        currency: CurrencyCode,
        lines: List[LineInput],
        issuedOn: LocalDate,
        dueOn: LocalDate,
        deliveryMode: InvoiceDeliveryMode,
        notes: Option[Body]
    ): F[Either[Error, Invoice]] = {

      val precheck: F[Either[Error, Unit]] =
        for {
          b <- businesses.find(billerId)
          p <- businesses.find(payerId)
        } yield (b, p) match {
          case (None, _)                                         => Left(Error.BillerNotFound)
          case (_, None)                                         => Left(Error.PayerNotFound)
          case (Some(b), _) if b.kybStatus != KybStatus.Approved => Left(Error.KybNotApproved)
          case _ if lines.isEmpty                                => Left(Error.NoLines)
          case _ if dueOn.isBefore(issuedOn)                     => Left(Error.InvalidDueDate)
          case _                                                 => Right(())
        }

      precheck.map(_ *> priceLines(lines)).flatMap {
        case Left(err)     => Sync[F].pure(Left(err))
        case Right(priced) =>
          for {
            now   <- Clock[F].realTimeInstant
            invId  = InvoiceId.assume(UuidGen.next())
            auto   = deliveryMode == InvoiceDeliveryMode.Auto
            saved <- invoices.issue(billerId) { number =>
                       val invoice = Invoice(
                         id = invId,
                         number = number,
                         billerId = billerId,
                         payerId = payerId,
                         agreementId = agreementId,
                         currency = currency,
                         netMinor = priced.total.net,
                         taxMinor = priced.total.tax,
                         totalMinor = priced.total.total,
                         issuedOn = issuedOn,
                         dueOn = dueOn,
                         status = if (auto) InvoiceStatus.Sent else InvoiceStatus.Draft,
                         deliveryMode = deliveryMode,
                         notes = notes,
                         createdAt = now,
                         sentAt = Option.when(auto)(now),
                         paidAt = None
                       )
                       (invoice, priced.lines.map((in, sums) => buildLine(invId, in, sums)))
                     }
            _ <- Sync[F].whenA(auto)(notify(saved))
          } yield Right(saved)
      }
    }

    def send(invoiceId: InvoiceId, billerId: BusinessId): F[Either[Error, Invoice]] =
      Clock[F].realTimeInstant
        .flatMap(invoices.markSent(invoiceId, billerId, _))
        .flatTap(_.traverse_(notify))
        .map(_.leftMap {
          case Invoices.ChangeRefused.NotFound    => Error.NotFound
          case Invoices.ChangeRefused.WrongStatus => Error.AlreadySent
        })

    def cancel(invoiceId: InvoiceId, billerId: BusinessId): F[Either[Error, Unit]] =
      invoices
        .cancel(invoiceId, billerId)
        .map(_.leftMap {
          case Invoices.ChangeRefused.NotFound    => Error.NotFound
          case Invoices.ChangeRefused.WrongStatus => Error.NotCancellable
        })

    private def notify(inv: Invoice): F[Unit] =
      lookupContact(inv.payerId).flatMap(_.traverse_(notifications.emailInvoiceSent(_, inv)))
  }

  private final case class Sums(net: AmountMinor, tax: TaxMinor, total: AmountMinor)

  private final case class Priced(lines: List[(LineInput, Sums)], total: Sums)

  private def priceLines(lines: List[LineInput]): Either[Error, Priced] =
    for {
      priced <- lines.traverse(in => priceLine(in).map(sums => (in, sums)))
      net     = priced.map((_, sums) => BigDecimal(sums.net.value)).sum
      tax     = priced.map((_, sums) => BigDecimal(sums.tax.value)).sum
      total  <- sumsOf(net, tax)
    } yield Priced(priced, total)

  /**
    * Fractions of a minor unit are cut off, and a line costs at least one minor unit.
    */
  private def priceLine(in: LineInput): Either[Error, Sums] = {
    val net = in.quantity.value * BigDecimal(in.unitPriceMinor.value)
    val tax = net * in.taxBps.value / 10_000
    sumsOf(wholeUnits(net).max(BigDecimal(1)), wholeUnits(tax))
  }

  private def wholeUnits(amount: BigDecimal): BigDecimal =
    amount.setScale(0, BigDecimal.RoundingMode.DOWN)

  private def sumsOf(net: BigDecimal, tax: BigDecimal): Either[Error, Sums] = {
    def amount(value: BigDecimal): Option[AmountMinor] =
      Option.when(value.isValidLong)(value.toLong).flatMap(AmountMinor.option(_))
    val taxMinor = Option.when(tax.isValidLong)(tax.toLong).flatMap(TaxMinor.option(_))
    (amount(net), taxMinor, amount(net + tax)).mapN(Sums.apply).toRight(Error.AmountOutOfRange)
  }

  private def buildLine(invoiceId: InvoiceId, in: LineInput, sums: Sums): InvoiceLine =
    InvoiceLine(
      id = InvoiceLineId.assume(UuidGen.next()),
      invoiceId = invoiceId,
      serviceId = in.serviceId,
      description = in.description,
      quantity = in.quantity,
      unitPriceMinor = in.unitPriceMinor,
      taxBps = in.taxBps,
      netMinor = sums.net,
      taxMinor = sums.tax,
      totalMinor = sums.total
    )

}
