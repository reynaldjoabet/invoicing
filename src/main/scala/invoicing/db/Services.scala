package invoicing.db

import cats.effect.*
import cats.syntax.all.*

import invoicing.domain.*
import skunk.*
import skunk.data.Arr
import skunk.implicits.*

trait Services[F[_]] {

  def create(s: Service): F[Service]
  def listFor(billerId: BusinessId, includeArchived: Boolean): F[List[Service]]
  def find(id: ServiceId): F[Option[Service]]

  /**
    * The services with these ids, in no particular order; ids that don't exist are left out.
    */
  def findAll(ids: List[ServiceId]): F[List[Service]]

  /**
    * Archives the biller's own service. False when there is no such service.
    */
  def archive(id: ServiceId, billerId: BusinessId): F[Boolean]

}

object Services {

  import Codecs.{businessId as businessIdC, service as serviceC, serviceId as serviceIdC}
  import skunk.codec.all.{_uuid, bool}

  def make[F[_]: Concurrent](pool: Resource[F, Session[F]]): Services[F] = new Services[F] {
    def create(s: Service): F[Service] =
      pool.use(_.unique(Q.insert)(s))
    def listFor(billerId: BusinessId, includeArchived: Boolean): F[List[Service]] =
      pool.use(_.execute(Q.listFor)((billerId, includeArchived)))
    def find(id: ServiceId): F[Option[Service]] =
      pool.use(_.option(Q.byId)(id))
    def findAll(ids: List[ServiceId]): F[List[Service]] =
      pool.use(_.execute(Q.byIds)(Arr(ids.map(_.value)*)))
    def archive(id: ServiceId, billerId: BusinessId): F[Boolean] =
      pool.use(_.option(Q.archive)((id, billerId))).map(_.isDefined)
  }

  private object Q {

    val insert: Query[Service, Service] =
      sql"""INSERT INTO services (id, biller_id, title, description, kind, interval,
                                  unit_price_minor, currency, tax_bps, archived, created_at)
            VALUES ${serviceC.values}
            RETURNING id, biller_id, title, description, kind, interval,
                      unit_price_minor, currency, tax_bps, archived, created_at""".query(serviceC)

    val listFor: Query[(BusinessId, Boolean), Service] =
      sql"""SELECT id, biller_id, title, description, kind, interval,
                   unit_price_minor, currency, tax_bps, archived, created_at
            FROM services
            WHERE biller_id = $businessIdC AND ($bool OR NOT archived)
            ORDER BY archived, title, id LIMIT 500""".query(serviceC)

    val byId: Query[ServiceId, Service] =
      sql"""SELECT id, biller_id, title, description, kind, interval,
                   unit_price_minor, currency, tax_bps, archived, created_at
            FROM services WHERE id = $serviceIdC""".query(serviceC)

    val byIds: Query[Arr[java.util.UUID], Service] =
      sql"""SELECT id, biller_id, title, description, kind, interval,
                   unit_price_minor, currency, tax_bps, archived, created_at
            FROM services WHERE id = ANY(${_uuid})""".query(serviceC)

    val archive: Query[(ServiceId, BusinessId), ServiceId] =
      sql"""UPDATE services SET archived = true
            WHERE id = $serviceIdC AND biller_id = $businessIdC RETURNING id""".query(serviceIdC)

  }

}
