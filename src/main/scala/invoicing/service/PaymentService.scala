package invoicing.service

import cats.effect.*
import cats.syntax.all.*

import invoicing.db.*
import invoicing.domain.*
import invoicing.external.{Notifications, PaymentRail}

/**
  * Settling an invoice.
  *
  * Cross-currency rule: if the payer's selected bank account is not in the invoice's currency, we
  * ask the payment rail for an FX rate and debit the payer's account in *its* currency. The receipt
  * records the rate used so the payer's accountants can reconcile against their statements.
  *
  * `payAuto` is the entry point the InvoicingService calls when the payer's mode for this biller is
  * `AutoDebit`.
  */
trait PaymentService[F[_]] {

  /**
    * Pays an invoice addressed to `payerId`. Of several calls at once for one invoice, one reaches
    * the rail; the others get `PaymentInProgress` or `NotPayable`.
    */
  def pay(
      invoiceId: InvoiceId,
      payerId: BusinessId,
      bankAccountId: BankAccountId
  ): F[Either[PaymentService.Error, Payment]]

  /**
    * Used by the auto-debit flow: looks up payer prefs + default account and pays.
    */
  def payAuto(
      invoice: Invoice,
      prefs: PaymentPreference,
      payerAccounts: List[BankAccount]
  ): F[Either[PaymentService.Error, Payment]]

}

object PaymentService {

  enum Error derives CanEqual {

    case InvoiceNotFound
    case NotPayable
    case PaymentInProgress
    case BankAccountNotFound
    case BankAccountMismatch
    case BillerNotApproved
    case BillerHasNoAccount

    /**
      * The rail refused the transfer. The reason is on the stored payment.
      */
    case RailFailure

    /**
      * The rail didn't answer, so the money may have moved. The payment stays open; paying again
      * from the same account after a minute repeats the same transfer and gets its result.
      */
    case OutcomeUnknown

  }

  def make[F[_]: Sync](
      invoices: Invoices[F],
      payments: Payments[F],
      bankAccounts: BankAccounts[F],
      businesses: Businesses[F],
      rail: PaymentRail[F],
      notifications: Notifications[F],
      payerContact: BusinessId => F[Option[Email]],
      billerContact: BusinessId => F[Option[Email]]
  ): PaymentService[F] = new PaymentService[F] {

    def pay(
        invoiceId: InvoiceId,
        payerId: BusinessId,
        bankAccountId: BankAccountId
    ): F[Either[Error, Payment]] = {
      val gate: F[Either[Error, (Invoice, BankAccount)]] =
        for {
          inv  <- invoices.find(invoiceId).map(_.filter(_.payerId == payerId))
          acct <- bankAccounts.find(bankAccountId)
        } yield (inv, acct) match {
          case (None, _)                                       => Left(Error.InvoiceNotFound)
          case (_, None)                                       => Left(Error.BankAccountNotFound)
          case (Some(i), _) if !i.status.payable               => Left(Error.NotPayable)
          case (Some(i), Some(a)) if a.businessId != i.payerId => Left(Error.BankAccountMismatch)
          case (Some(i), Some(a))                              => Right((i, a))
        }

      gate.flatMap {
        case Left(err)            => Sync[F].pure(Left(err))
        case Right((inv, payerA)) => runRail(inv, payerA)
      }
    }

    def payAuto(
        invoice: Invoice,
        prefs: PaymentPreference,
        payerAccounts: List[BankAccount]
    ): F[Either[Error, Payment]] = {
      val preferred = prefs.defaultBankAccountId.flatMap(id => payerAccounts.find(_.id == id))
      val fallback  = payerAccounts.find(_.isDefault).orElse(payerAccounts.headOption)
      preferred.orElse(fallback) match {
        case None    => Sync[F].pure(Left(Error.BankAccountNotFound))
        case Some(a) => runRail(invoice, a)
      }
    }

    private def runRail(inv: Invoice, payerAcc: BankAccount): F[Either[Error, Payment]] = {
      // Gate the rail on biller KYB — never settle to an unverified payee.
      val billerGate: F[Either[Error, Unit]] =
        businesses.find(inv.billerId).map {
          case Some(b) if b.kybStatus == KybStatus.Approved => Right(())
          case _                                            => Left(Error.BillerNotApproved)
        }

      val workflow: F[Either[Error, Payment]] =
        // The biller's default account in the invoice's currency is where funds land.
        bankAccounts.listFor(inv.billerId).flatMap { billerAccs =>
          billerAccs
            .find(a => a.isDefault && a.currency == inv.currency)
            .orElse(billerAccs.headOption) match {
            case None            => Sync[F].pure(Left(Error.BillerHasNoAccount))
            case Some(billerAcc) =>
              for {
                // FX if payer's account currency differs from invoice currency.
                fxOpt <- if (payerAcc.currency == inv.currency) Sync[F].pure(None)
                         else rail.fxRate(payerAcc.currency, inv.currency).map(Some(_))
                now <- Clock[F].realTimeInstant
                // We always settle in the invoice currency; the rail converts the amount for the
                // payer's account.
                payment = Payment(
                            id = PaymentId.assume(UuidGen.next()),
                            invoiceId = inv.id,
                            bankAccountId = payerAcc.id,
                            amountMinor = inv.totalMinor,
                            currency = inv.currency,
                            fxRateApplied = fxOpt,
                            status = PaymentStatus.Initiated,
                            railRef = None,
                            failureReason = None,
                            initiatedAt = now,
                            completedAt = None
                          )
                // Not cancelable from here on: a client that hangs up must not leave a transfer
                // whose result was never recorded.
                out <- Sync[F].uncancelable { _ =>
                         payments.start(payment, inv.payerId).flatMap {
                           case Left(refused) => Sync[F].pure(Left(toError(refused)))
                           case Right(saved)  => settle(inv, saved, payerAcc, billerAcc)
                         }
                       }
                _ <- out.traverse_(p =>
                       Sync[F].whenA(p.status == PaymentStatus.Captured)(notifyPaid(inv))
                     )
              } yield out
          }
        }

      billerGate.flatMap {
        case Left(err) => Sync[F].pure(Left(err))
        case Right(_)  => workflow
      }
    }

    /**
      * Moves the money for a payment that is stored already, and records how it went.
      */
    private def settle(
        inv: Invoice,
        payment: Payment,
        from: BankAccount,
        to: BankAccount
    ): F[Either[Error, Payment]] =
      for {
        // The payment's own values, so that a repeated transfer is the same as the first.
        answer <- rail
                    .transfer(
                      payment.id,
                      from,
                      to,
                      payment.amountMinor,
                      payment.currency,
                      s"inv:${inv.number.value}"
                    )
                    .attempt
        at  <- Clock[F].realTimeInstant
        out <- answer match {
                 case Right(Right(receipt)) =>
                   payments
                     .complete(payment, receipt.status, Some(receipt.railRef), None, at)
                     .map(Right(_))
                 case Right(Left(refused)) =>
                   payments
                     .complete(payment, PaymentStatus.Failed, None, Some(refused.reason), at)
                     .as(Left(Error.RailFailure))
                 case Left(err) =>
                   val msg = Option(err.getMessage).getOrElse(err.getClass.getSimpleName)
                   payments
                     .noteUnknown(payment, s"no answer from the rail: $msg")
                     .as(Left(Error.OutcomeUnknown))
               }
      } yield out

    private def notifyPaid(inv: Invoice): F[Unit] =
      List(billerContact(inv.billerId), payerContact(inv.payerId)).traverse_(
        _.flatMap(_.traverse_(notifications.emailInvoicePaid(_, inv)))
      )
  }

  private def toError(refused: Payments.StartRefused): Error = refused match {
    case Payments.StartRefused.InvoiceNotFound   => Error.InvoiceNotFound
    case Payments.StartRefused.NotPayable        => Error.NotPayable
    case Payments.StartRefused.AlreadyInProgress => Error.PaymentInProgress
  }

}
