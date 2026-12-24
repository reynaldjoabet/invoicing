package invoicing.db

import java.time.{Instant, OffsetDateTime, ZoneOffset}

import cats.effect.*
import cats.syntax.all.*

import invoicing.domain.*
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

trait Businesses[F[_]] {

  /**
    * Stores the business and its owner's membership together, so that no business is left without
    * an owner.
    */
  def create(b: Business, owner: Membership): F[Business]

  def find(id: BusinessId): F[Option[Business]]
  def updateKyb(id: BusinessId, status: KybStatus): F[Unit]

  // ---- memberships ----

  /**
    * Returns the membership that is there already when the user was added before.
    */
  def addMember(m: Membership): F[Membership]

  /**
    * Accepts the user's own invitation. False when there is no open invitation with this id.
    */
  def acceptMembership(id: MembershipId, userId: UserId, at: Instant): F[Boolean]

  /**
    * Is the user a member who has accepted the invitation?
    */
  def isMember(userId: UserId, businessId: BusinessId): F[Boolean]

  /**
    * Where to write to: the owner's address or, without an owner, that of the first member.
    */
  def contactEmail(businessId: BusinessId): F[Option[Email]]

}

object Businesses {

  import Codecs.{
    business as businessC,
    businessId as businessIdC,
    email as emailC,
    kybStatus as kybC,
    membership as memC,
    membershipId as memIdC,
    userId as userIdC
  }

  def make[F[_]: Concurrent](pool: Resource[F, Session[F]]): Businesses[F] = new Businesses[F] {

    def create(b: Business, owner: Membership): F[Business] =
      pool.use { s =>
        s.transaction.surround {
          s.unique(Q.insert)(b) <* s.unique(Q.insertMem)(owner)
        }
      }

    def find(id: BusinessId): F[Option[Business]] =
      pool.use(_.option(Q.byId)(id))

    def updateKyb(id: BusinessId, status: KybStatus): F[Unit] =
      pool.use(s =>
        s.transaction.surround(s.execute(Q.setKyb)((status, id)).flatMap(expectOneRow[F]))
      )

    def addMember(m: Membership): F[Membership] =
      pool.use(_.unique(Q.insertMem)(m))

    def acceptMembership(id: MembershipId, userId: UserId, at: Instant): F[Boolean] =
      pool.use(_.option(Q.acceptMem)((at.atOffset(ZoneOffset.UTC), id, userId))).map(_.isDefined)

    def isMember(userId: UserId, businessId: BusinessId): F[Boolean] =
      pool.use(_.unique(Q.isMember)((userId, businessId)))

    def contactEmail(businessId: BusinessId): F[Option[Email]] =
      pool.use(_.option(Q.contactEmail)(businessId))
  }

  private object Q {

    val insert: Query[Business, Business] =
      sql"""INSERT INTO businesses (id, name, country, vat, ein, default_currency, kyb_status, created_at)
            VALUES ${businessC.values}
            RETURNING id, name, country, vat, ein, default_currency, kyb_status, created_at"""
        .query(businessC)

    val byId: Query[BusinessId, Business] =
      sql"""SELECT id, name, country, vat, ein, default_currency, kyb_status, created_at
            FROM businesses WHERE id = $businessIdC""".query(businessC)

    val setKyb: Command[(KybStatus, BusinessId)] =
      sql"UPDATE businesses SET kyb_status = $kybC WHERE id = $businessIdC".command

    // DO SELECT is new in PostgreSQL 19: it returns the existing row without writing to it.
    val insertMem: Query[Membership, Membership] =
      sql"""INSERT INTO memberships (id, user_id, business_id, role, invited_at, accepted_at)
            VALUES ${memC.values}
            ON CONFLICT (user_id, business_id) DO SELECT
            RETURNING id, user_id, business_id, role, invited_at, accepted_at""".query(memC)

    val acceptMem: Query[(OffsetDateTime, MembershipId, UserId), MembershipId] =
      sql"""UPDATE memberships SET accepted_at = $timestamptz
            WHERE id = $memIdC AND user_id = $userIdC AND accepted_at IS NULL
            RETURNING id""".query(memIdC)

    val isMember: Query[(UserId, BusinessId), Boolean] =
      sql"""SELECT EXISTS (SELECT 1 FROM memberships
                           WHERE user_id = $userIdC AND business_id = $businessIdC
                             AND accepted_at IS NOT NULL)""".query(bool)

    val contactEmail: Query[BusinessId, Email] =
      sql"""SELECT u.email FROM memberships m JOIN users u ON u.id = m.user_id
            WHERE m.business_id = $businessIdC AND m.accepted_at IS NOT NULL
            ORDER BY m.role = 'owner' DESC, m.accepted_at, m.id LIMIT 1""".query(emailC)

  }

}
