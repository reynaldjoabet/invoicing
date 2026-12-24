package invoicing.db

import java.time.{Instant, ZoneOffset}

import invoicing.domain.*
import skunk.*
import skunk.codec.all.*
import skunk.data.Arr
import skunk.implicits.*

object Codecs {

  // ---- identifier codecs ----
  val userId: Codec[UserId]               = uuid.imap(UserId.assume)(_.value)
  val businessId: Codec[BusinessId]       = uuid.imap(BusinessId.assume)(_.value)
  val membershipId: Codec[MembershipId]   = uuid.imap(MembershipId.assume)(_.value)
  val bankAccountId: Codec[BankAccountId] = uuid.imap(BankAccountId.assume)(_.value)
  val serviceId: Codec[ServiceId]         = uuid.imap(ServiceId.assume)(_.value)
  val agreementId: Codec[AgreementId]     = uuid.imap(AgreementId.assume)(_.value)
  val invoiceId: Codec[InvoiceId]         = uuid.imap(InvoiceId.assume)(_.value)
  val invoiceLineId: Codec[InvoiceLineId] = uuid.imap(InvoiceLineId.assume)(_.value)
  val paymentId: Codec[PaymentId]         = uuid.imap(PaymentId.assume)(_.value)

  // ---- scalars ----
  // `either` checks what the database returns against the type's own rule.
  val email: Codec[Email]                 = varchar(254).eimap(Email.either(_))(_.value)
  val passwordHash: Codec[PasswordHash]   = varchar(120).eimap(PasswordHash.either(_))(_.value)
  val fullName: Codec[FullName]           = varchar(200).eimap(FullName.either(_))(_.value)
  val businessName: Codec[BusinessName]   = varchar(200).eimap(BusinessName.either(_))(_.value)
  val countryCode: Codec[CountryCode]     = bpchar(2).eimap(CountryCode.either(_))(_.value)
  val vatNumber: Codec[VatNumber]         = varchar(16).eimap(VatNumber.either(_))(_.value)
  val einNumber: Codec[EinNumber]         = bpchar(9).eimap(EinNumber.either(_))(_.value)
  val currency: Codec[CurrencyCode]       = bpchar(3).eimap(CurrencyCode.either(_))(_.value)
  val amountMinor: Codec[AmountMinor]     = int8.eimap(AmountMinor.either(_))(_.value)
  val taxMinor: Codec[TaxMinor]           = int8.eimap(TaxMinor.either(_))(_.value)
  val lineQty: Codec[LineQty]             = numeric(38, 18).eimap(LineQty.either(_))(_.value)
  val taxBps: Codec[TaxBps]               = int4.eimap(TaxBps.either(_))(_.value)
  val iban: Codec[Iban]                   = varchar(34).eimap(Iban.either(_))(_.value)
  val bic: Codec[Bic]                     = varchar(11).eimap(Bic.either(_))(_.value)
  val routingNumber: Codec[RoutingNumber] = bpchar(9).eimap(RoutingNumber.either(_))(_.value)
  val accountNumber: Codec[AccountNumber] = varchar(34).eimap(AccountNumber.either(_))(_.value)
  val invoiceNumber: Codec[InvoiceNumber] = varchar(40).eimap(InvoiceNumber.either(_))(_.value)
  val title: Codec[Title]                 = varchar(200).eimap(Title.either(_))(_.value)
  val body: Codec[Body]                   = text.eimap(Body.either(_))(_.value)
  val pageSize: Codec[PageSize]           = int4.eimap(PageSize.either(_))(size => size)

  private val serviceIds: Codec[List[ServiceId]] =
    _uuid.imap(_.flattenTo(List).map(ServiceId.assume))(ids => Arr(ids.map(_.value)*))

  // ---- enums ----
  val businessRole: Codec[BusinessRole] = varchar(16).eimap(BusinessRole.parse)(BusinessRole.render)

  val kybStatus: Codec[KybStatus] = varchar(16).eimap[KybStatus] {
    case "not_started" => Right(KybStatus.NotStarted)
    case "pending"     => Right(KybStatus.Pending)
    case "approved"    => Right(KybStatus.Approved)
    case "rejected"    => Right(KybStatus.Rejected)
    case o             => Left(s"unknown kyb status: $o")
  } {
    case KybStatus.NotStarted => "not_started"
    case KybStatus.Pending    => "pending"
    case KybStatus.Approved   => "approved"
    case KybStatus.Rejected   => "rejected"
  }

  val serviceKind: Codec[ServiceKind] = varchar(16).eimap[ServiceKind] {
    case "one_time"  => Right(ServiceKind.OneTime)
    case "recurring" => Right(ServiceKind.Recurring)
    case o           => Left(s"unknown service kind: $o")
  } {
    case ServiceKind.OneTime   => "one_time"
    case ServiceKind.Recurring => "recurring"
  }

  val recurringInterval: Codec[RecurringInterval] = varchar(16).eimap[RecurringInterval] {
    case "weekly"    => Right(RecurringInterval.Weekly)
    case "monthly"   => Right(RecurringInterval.Monthly)
    case "quarterly" => Right(RecurringInterval.Quarterly)
    case "annual"    => Right(RecurringInterval.Annual)
    case o           => Left(s"unknown interval: $o")
  }(_.toString.toLowerCase)

  val agreementStatus: Codec[AgreementStatus] = varchar(16).eimap[AgreementStatus] {
    case "draft"      => Right(AgreementStatus.Draft)
    case "sent"       => Right(AgreementStatus.Sent)
    case "signed"     => Right(AgreementStatus.Signed)
    case "rejected"   => Right(AgreementStatus.Rejected)
    case "terminated" => Right(AgreementStatus.Terminated)
    case o            => Left(s"unknown agreement status: $o")
  }(_.toString.toLowerCase)

  val invoiceStatus: Codec[InvoiceStatus] = varchar(20).eimap[InvoiceStatus] {
    case "draft"          => Right(InvoiceStatus.Draft)
    case "sent"           => Right(InvoiceStatus.Sent)
    case "paid"           => Right(InvoiceStatus.Paid)
    case "partially_paid" => Right(InvoiceStatus.PartiallyPaid)
    case "cancelled"      => Right(InvoiceStatus.Cancelled)
    case "overdue"        => Right(InvoiceStatus.Overdue)
    case o                => Left(s"unknown invoice status: $o")
  } {
    case InvoiceStatus.Draft         => "draft"
    case InvoiceStatus.Sent          => "sent"
    case InvoiceStatus.Paid          => "paid"
    case InvoiceStatus.PartiallyPaid => "partially_paid"
    case InvoiceStatus.Cancelled     => "cancelled"
    case InvoiceStatus.Overdue       => "overdue"
  }

  val invoiceDeliveryMode: Codec[InvoiceDeliveryMode] = varchar(8).eimap[InvoiceDeliveryMode] {
    case "manual" => Right(InvoiceDeliveryMode.Manual)
    case "auto"   => Right(InvoiceDeliveryMode.Auto)
    case o        => Left(s"unknown delivery mode: $o")
  }(_.toString.toLowerCase)

  val autoPaymentMode: Codec[AutoPaymentMode] = varchar(16).eimap[AutoPaymentMode] {
    case "manual_approval" => Right(AutoPaymentMode.ManualApproval)
    case "auto_debit"      => Right(AutoPaymentMode.AutoDebit)
    case o                 => Left(s"unknown payment mode: $o")
  } {
    case AutoPaymentMode.ManualApproval => "manual_approval"
    case AutoPaymentMode.AutoDebit      => "auto_debit"
  }

  val paymentStatus: Codec[PaymentStatus] = varchar(16).eimap[PaymentStatus] {
    case "initiated"  => Right(PaymentStatus.Initiated)
    case "authorised" => Right(PaymentStatus.Authorised)
    case "captured"   => Right(PaymentStatus.Captured)
    case "failed"     => Right(PaymentStatus.Failed)
    case "refunded"   => Right(PaymentStatus.Refunded)
    case o            => Left(s"unknown payment status: $o")
  }(_.toString.toLowerCase)

  val bankAccountType: Codec[BankAccountType] = varchar(16).eimap[BankAccountType] {
    case "iban"   => Right(BankAccountType.Iban)
    case "us_ach" => Right(BankAccountType.UsAch)
    case "other"  => Right(BankAccountType.Other)
    case o        => Left(s"unknown bank account type: $o")
  } {
    case BankAccountType.Iban  => "iban"
    case BankAccountType.UsAch => "us_ach"
    case BankAccountType.Other => "other"
  }

  private val instant: Codec[Instant] =
    timestamptz.imap(_.toInstant)(_.atOffset(ZoneOffset.UTC))

  // ---- aggregates ----
  // Fields in the order of the case class, which is also the order of the columns in the queries.

  val user: Codec[User] =
    (userId *: email *: passwordHash *: fullName *: instant).to[User]

  val business: Codec[Business] =
    (businessId *: businessName *: countryCode *: vatNumber.opt *: einNumber.opt *: currency *:
      kybStatus *: instant).to[Business]

  val membership: Codec[Membership] =
    (membershipId *: userId *: businessId *: businessRole *: instant *: instant.opt).to[Membership]

  val bankAccount: Codec[BankAccount] =
    (bankAccountId *: businessId *: bankAccountType *: fullName *: iban.opt *: bic.opt *:
      routingNumber.opt *: accountNumber.opt *: currency *: bool *: instant).to[BankAccount]

  val service: Codec[Service] =
    (serviceId *: businessId *: title *: body *: serviceKind *: recurringInterval.opt *:
      amountMinor *: currency *: taxBps *: bool *: instant).to[Service]

  val agreement: Codec[Agreement] =
    (agreementId *: businessId *: businessId *: title *: body *: currency *: agreementStatus *:
      serviceIds *: instant.opt *: instant.opt *: instant.opt *: instant).to[Agreement]

  val invoice: Codec[Invoice] =
    (invoiceId *: invoiceNumber *: businessId *: businessId *: agreementId.opt *: currency *:
      amountMinor *: taxMinor *: amountMinor *: date *: date *: invoiceStatus *:
      invoiceDeliveryMode *: body.opt *: instant *: instant.opt *: instant.opt).to[Invoice]

  val invoiceLine: Codec[InvoiceLine] =
    (invoiceLineId *: invoiceId *: serviceId.opt *: title *: lineQty *: amountMinor *: taxBps *:
      amountMinor *: taxMinor *: amountMinor).to[InvoiceLine]

  val payment: Codec[Payment] =
    (paymentId *: invoiceId *: bankAccountId *: amountMinor *: currency *: numeric(20, 10).opt *:
      paymentStatus *: varchar(128).opt *: varchar(512).opt *: instant *: instant.opt).to[Payment]

}
