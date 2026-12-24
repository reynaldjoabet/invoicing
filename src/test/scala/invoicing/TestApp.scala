package invoicing

import java.time.LocalDate

import cats.effect.*
import cats.syntax.all.*

import invoicing.db.*
import invoicing.domain.*
import invoicing.external.*
import invoicing.http.Routes
import invoicing.service.*
import org.http4s.HttpApp
import skunk.Session

/**
  * The application's own repositories, services and routes on a test database, with a payment rail
  * that counts its transfers.
  */
final class TestApp(
    val pool: Resource[IO, Session[IO]],
    val transfers: Ref[IO, List[PaymentId]],
    transfer: IO[TestApp.Answer]
) {

  val users: Users[IO]               = Users.make(pool)
  val businesses: Businesses[IO]     = Businesses.make(pool)
  val bankAccounts: BankAccounts[IO] = BankAccounts.make(pool)
  val services: Services[IO]         = Services.make(pool)
  val agreements: Agreements[IO]     = Agreements.make(pool)
  val invoices: Invoices[IO]         = Invoices.make(pool)
  val payments: Payments[IO]         = Payments.make(pool)

  private val rail: PaymentRail[IO] = new PaymentRail[IO] {
    def transfer(
        key: PaymentId,
        from: BankAccount,
        to: BankAccount,
        amount: AmountMinor,
        currency: CurrencyCode,
        reference: String
    ): IO[TestApp.Answer]                                            = transfers.update(key :: _) *> TestApp.this.transfer
    def refund(railRef: String, amount: AmountMinor): IO[Unit]       = IO.unit
    def fxRate(from: CurrencyCode, to: CurrencyCode): IO[BigDecimal] = IO.pure(BigDecimal(1))
  }

  private val notifications: Notifications[IO] = new Notifications[IO] {
    def emailInvoiceSent(to: Email, invoice: Invoice): IO[Unit]       = IO.unit
    def emailInvoicePaid(to: Email, invoice: Invoice): IO[Unit]       = IO.unit
    def emailAgreementSent(to: Email, agreement: Agreement): IO[Unit] = IO.unit
    def emailKybUpdate(to: Email, business: Business): IO[Unit]       = IO.unit
  }

  private val kyb: Kyb[IO] = new Kyb[IO] {
    def submit(business: Business): IO[Kyb.Decision] = IO.pure(Kyb.Decision.Approved)
    def status(ref: String): IO[Kyb.Decision]        = IO.pure(Kyb.Decision.Approved)
  }

  val auth: Auth[IO]             = Auth.make(users)
  val onboarding: Onboarding[IO] = Onboarding.make(users, businesses, kyb, notifications)

  val invoicing: InvoicingService[IO] =
    InvoicingService.make(businesses, invoices, notifications, businesses.contactEmail)

  val paying: PaymentService[IO] = PaymentService.make(
    invoices,
    payments,
    bankAccounts,
    businesses,
    rail,
    notifications,
    payerContact = businesses.contactEmail,
    billerContact = businesses.contactEmail
  )

  val agreeing: AgreementService[IO] =
    AgreementService.make(agreements, notifications, businesses.contactEmail)

  val http: HttpApp[IO] = Routes[IO](
    auth,
    users,
    businesses,
    bankAccounts,
    services,
    agreements,
    invoices,
    payments,
    onboarding,
    invoicing,
    paying,
    agreeing
  ).routes.orNotFound

  // ---- test data ----

  def user(email: String): IO[User] =
    for {
      address <- IO.fromEither(Email.either(email).leftMap(IllegalArgumentException(_)))
      now     <- IO.realTimeInstant
      created <- users.create(
                   User(
                     UserId.assume(UuidGen.next()),
                     address,
                     PasswordHash("not-a-real-hash"),
                     FullName("Test User"),
                     now
                   )
                 )
      saved <- IO.fromOption(created)(IllegalStateException(s"$email is taken"))
    } yield saved

  /**
    * An approved business with an owner and a default account in euros.
    */
  def company(ownerEmail: String): IO[TestApp.Company] =
    for {
      owner   <- user(ownerEmail)
      created <- onboarding.createBusiness(
                   owner.id,
                   BusinessName("Test GmbH"),
                   CountryCode.DE,
                   Some(VatNumber("DE123456789")),
                   None,
                   CurrencyCode.EUR
                 )
      business <- TestApp.right(created)
      _        <- businesses.updateKyb(business.id, KybStatus.Approved)
      now      <- IO.realTimeInstant
      account  <- bankAccounts.add(
                   BankAccount(
                     BankAccountId.assume(UuidGen.next()),
                     business.id,
                     BankAccountType.Iban,
                     FullName("Test GmbH"),
                     Some(Iban("DE89370400440532013000")),
                     None,
                     None,
                     None,
                     CurrencyCode.EUR,
                     isDefault = true,
                     now
                   )
                 )
    } yield TestApp.Company(owner, business.id, account.id)

  def service(biller: BusinessId): IO[Service] =
    IO.realTimeInstant.flatMap(now =>
      services.create(
        Service(
          ServiceId.assume(UuidGen.next()),
          biller,
          Title("Support"),
          Body("Monthly support"),
          ServiceKind.Recurring,
          Some(RecurringInterval.Monthly),
          AmountMinor(1000L),
          CurrencyCode.EUR,
          TaxBps(1900),
          archived = false,
          now
        )
      )
    )

  def issue(
      biller: BusinessId,
      payer: BusinessId,
      mode: InvoiceDeliveryMode = InvoiceDeliveryMode.Auto,
      lines: List[InvoicingService.LineInput] = List(TestApp.line)
  ): IO[Either[InvoicingService.Error, Invoice]] =
    invoicing.issue(
      biller,
      payer,
      None,
      CurrencyCode.EUR,
      lines,
      LocalDate.of(2026, 12, 1),
      LocalDate.of(2026, 12, 15),
      mode,
      None
    )

}

object TestApp {

  final case class Company(owner: User, id: BusinessId, accountId: BankAccountId)

  val line: InvoicingService.LineInput = InvoicingService.LineInput(
    None,
    Title("Consulting"),
    LineQty.assume(BigDecimal("1.5")),
    AmountMinor(1000L),
    TaxBps(1900)
  )

  type Answer = Either[PaymentRail.Refused, PaymentRail.Receipt]

  val captured: IO[Answer] =
    IO.pure(Right(PaymentRail.Receipt("rail_test", PaymentStatus.Captured)))

  def make(transfer: IO[TestApp.Answer] = captured): Resource[IO, TestApp] =
    for {
      pool      <- TestDatabase.pool
      transfers <- Resource.eval(Ref.of[IO, List[PaymentId]](Nil))
    } yield TestApp(pool, transfers, transfer)

  def right[A](result: Either[Any, A]): IO[A] =
    IO.fromEither(result.leftMap(error => IllegalStateException(s"unexpected refusal: $error")))

}
