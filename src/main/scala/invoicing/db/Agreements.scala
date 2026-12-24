package invoicing.db

import java.time.{Instant, OffsetDateTime, ZoneOffset}
import java.util.UUID

import cats.effect.*
import cats.syntax.all.*

import invoicing.domain.*
import skunk.*
import skunk.codec.all.*
import skunk.data.Arr
import skunk.implicits.*

trait Agreements[F[_]] {

  /**
    * None when one of the services doesn't exist or belongs to another biller.
    */
  def create(a: Agreement): F[Option[Agreement]]

  def find(id: AgreementId): F[Option[Agreement]]

  /**
    * Newest first.
    */
  def listForBiller(id: BusinessId, page: Page[AgreementId]): F[List[Agreement]]

  /**
    * Newest first.
    */
  def listForPayer(id: BusinessId, page: Page[AgreementId]): F[List[Agreement]]

  /**
    * Newest first.
    */
  def listSigned(page: Page[AgreementId]): F[List[Agreement]]

  def markSent(id: AgreementId, billerId: BusinessId, at: Instant): F[Agreements.Changed]
  def markSigned(id: AgreementId, payerId: BusinessId, at: Instant): F[Agreements.Changed]
  def markRejected(id: AgreementId, payerId: BusinessId): F[Agreements.Changed]

  /**
    * Either side may end a signed agreement.
    */
  def markTerminated(id: AgreementId, partyId: BusinessId, at: Instant): F[Agreements.Changed]

}

object Agreements {

  enum ChangeRefused derives CanEqual {

    /**
      * There is no such agreement, or it isn't this business's to change.
      */
    case NotFound

    /**
      * The agreement's status doesn't allow the change.
      */
    case WrongStatus

  }

  type Changed = Either[ChangeRefused, Agreement]

  import Codecs.{
    agreement as agreementC,
    agreementId as agreementIdC,
    agreementStatus as statusC,
    body as bodyC,
    businessId as businessIdC,
    currency as currencyC,
    pageSize as pageSizeC,
    title as titleC
  }

  // Greater than every UUIDv7, so `id < MaxUuid` is the first page.
  private val MaxUuid: UUID = UUID(-1L, -1L)

  def make[F[_]: Concurrent](pool: Resource[F, Session[F]]): Agreements[F] = new Agreements[F] {

    def create(a: Agreement): F[Option[Agreement]] = {
      val wanted = a.serviceIds.distinct
      pool.use { s =>
        s.transaction.use { tx =>
          for {
            _      <- s.execute(Q.insert)(a)
            linked <- s.execute(Q.linkServices)((a.id, Arr(wanted.map(_.value)*), a.billerId))
            out    <- if (linked.size == wanted.size) s.option(Q.byId)(a.id)
                   else tx.rollback.as(None)
          } yield out
        }
      }
    }

    def find(id: AgreementId): F[Option[Agreement]] =
      pool.use(_.option(Q.byId)(id))

    def listForBiller(id: BusinessId, page: Page[AgreementId]): F[List[Agreement]] =
      pool.use { s =>
        page.before match {
          case None         => s.execute(Q.byBillerFirst)((id, page.size))
          case Some(before) => s.execute(Q.byBillerNext)((id, before, page.size))
        }
      }

    def listForPayer(id: BusinessId, page: Page[AgreementId]): F[List[Agreement]] =
      pool.use { s =>
        page.before match {
          case None         => s.execute(Q.byPayerFirst)((id, page.size))
          case Some(before) => s.execute(Q.byPayerNext)((id, before, page.size))
        }
      }

    def listSigned(page: Page[AgreementId]): F[List[Agreement]] =
      pool.use(_.execute(Q.signed)((page.before.getOrElse(AgreementId.assume(MaxUuid)), page.size)))

    def markSent(id: AgreementId, billerId: BusinessId, at: Instant): F[Changed] =
      change(id, billerId)(_.option(Q.send)((at.atOffset(ZoneOffset.UTC), id, billerId)))

    def markSigned(id: AgreementId, payerId: BusinessId, at: Instant): F[Changed] =
      change(id, payerId)(_.option(Q.sign)((at.atOffset(ZoneOffset.UTC), id, payerId)))

    def markRejected(id: AgreementId, payerId: BusinessId): F[Changed] =
      change(id, payerId)(_.option(Q.reject)((id, payerId)))

    def markTerminated(id: AgreementId, partyId: BusinessId, at: Instant): F[Changed] =
      change(id, partyId)(
        _.option(Q.terminate)((at.atOffset(ZoneOffset.UTC), id, partyId, partyId))
      )

    /**
      * Runs an update that also holds the conditions. When it changed nothing, says why.
      */
    private def change(id: AgreementId, partyId: BusinessId)(
        update: Session[F] => F[Option[Agreement]]
    ): F[Changed] =
      pool.use { s =>
        update(s).flatMap {
          case Some(changed) => Concurrent[F].pure(Right(changed))
          case None          =>
            s.option(Q.statusForParty)((id, partyId, partyId))
              .map(found =>
                Left(found.fold(ChangeRefused.NotFound)(_ => ChangeRefused.WrongStatus))
              )
        }
      }
  }

  private object Q {

    // The services come along as an array, so a list of agreements is one query.
    private val columns: Fragment[Void] =
      sql"""id, biller_id, payer_id, title, body, currency, status,
            ARRAY(SELECT l.service_id FROM agreement_services l
                  WHERE l.agreement_id = agreements.id ORDER BY l.service_id),
            sent_at, signed_at, terminated_at, created_at"""

    val insert: Command[Agreement] =
      sql"""INSERT INTO agreements (id, biller_id, payer_id, title, body, currency, status, created_at)
            VALUES ($agreementIdC, $businessIdC, $businessIdC, $titleC, $bodyC, $currencyC,
                    $statusC, $timestamptz)""".command.contramap(a =>
        (
          a.id,
          a.billerId,
          a.payerId,
          a.title,
          a.body,
          a.currency,
          a.status,
          a.createdAt.atOffset(ZoneOffset.UTC)
        )
      )

    val linkServices: Query[(AgreementId, Arr[UUID], BusinessId), UUID] =
      sql"""INSERT INTO agreement_services (agreement_id, service_id)
            SELECT $agreementIdC, id FROM services WHERE id = ANY(${_uuid}) AND biller_id = $businessIdC
            RETURNING service_id""".query(uuid)

    val byId: Query[AgreementId, Agreement] =
      sql"SELECT $columns FROM agreements WHERE id = $agreementIdC".query(agreementC)

    // Not ordered by id alone: PostgreSQL then walks the primary key backwards and filters, which
    // reads the whole table for a business with few or old rows.
    val byBillerFirst: Query[(BusinessId, PageSize), Agreement] =
      sql"""SELECT $columns FROM agreements WHERE biller_id = $businessIdC
            ORDER BY created_at DESC, id DESC LIMIT $pageSizeC""".query(agreementC)

    val byBillerNext: Query[(BusinessId, AgreementId, PageSize), Agreement] =
      sql"""SELECT $columns FROM agreements
            WHERE biller_id = $businessIdC
              AND (created_at, id) < (SELECT p.created_at, p.id FROM agreements p WHERE p.id = $agreementIdC)
            ORDER BY created_at DESC, id DESC LIMIT $pageSizeC""".query(agreementC)

    val byPayerFirst: Query[(BusinessId, PageSize), Agreement] =
      sql"""SELECT $columns FROM agreements WHERE payer_id = $businessIdC
            ORDER BY created_at DESC, id DESC LIMIT $pageSizeC""".query(agreementC)

    val byPayerNext: Query[(BusinessId, AgreementId, PageSize), Agreement] =
      sql"""SELECT $columns FROM agreements
            WHERE payer_id = $businessIdC
              AND (created_at, id) < (SELECT p.created_at, p.id FROM agreements p WHERE p.id = $agreementIdC)
            ORDER BY created_at DESC, id DESC LIMIT $pageSizeC""".query(agreementC)

    val signed: Query[(AgreementId, PageSize), Agreement] =
      sql"""SELECT $columns FROM agreements
            WHERE status = 'signed' AND id < $agreementIdC
            ORDER BY id DESC LIMIT $pageSizeC""".query(agreementC)

    val send: Query[(OffsetDateTime, AgreementId, BusinessId), Agreement] =
      sql"""UPDATE agreements SET status = 'sent', sent_at = $timestamptz
            WHERE id = $agreementIdC AND biller_id = $businessIdC AND status = 'draft'
            RETURNING $columns""".query(agreementC)

    val sign: Query[(OffsetDateTime, AgreementId, BusinessId), Agreement] =
      sql"""UPDATE agreements SET status = 'signed', signed_at = $timestamptz
            WHERE id = $agreementIdC AND payer_id = $businessIdC AND status = 'sent'
            RETURNING $columns""".query(agreementC)

    val reject: Query[(AgreementId, BusinessId), Agreement] =
      sql"""UPDATE agreements SET status = 'rejected'
            WHERE id = $agreementIdC AND payer_id = $businessIdC AND status = 'sent'
            RETURNING $columns""".query(agreementC)

    val terminate: Query[(OffsetDateTime, AgreementId, BusinessId, BusinessId), Agreement] =
      sql"""UPDATE agreements SET status = 'terminated', terminated_at = $timestamptz
            WHERE id = $agreementIdC AND (biller_id = $businessIdC OR payer_id = $businessIdC)
              AND status = 'signed'
            RETURNING $columns""".query(agreementC)

    val statusForParty: Query[(AgreementId, BusinessId, BusinessId), AgreementStatus] =
      sql"""SELECT status FROM agreements
            WHERE id = $agreementIdC AND (biller_id = $businessIdC OR payer_id = $businessIdC)"""
        .query(statusC)

  }

}
