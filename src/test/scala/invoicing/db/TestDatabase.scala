package invoicing.db

import java.sql.DriverManager
import java.util.UUID

import scala.io.Source
import scala.util.Using

import cats.effect.*

import invoicing.config.DbConfig
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import org.typelevel.otel4s.metrics.MeterProvider
import org.typelevel.otel4s.trace.TracerProvider
import skunk.Session

/**
  * One PostgreSQL container per test JVM, and a database of its own for each test: a copy of a
  * template in which the real schema.sql has run.
  */
object TestDatabase {

  private given TracerProvider[IO] = TracerProvider.noop
  private given MeterProvider[IO]  = MeterProvider.noop

  // Dependabot doesn't read this file: change it together with the version production uses.
  private val Image =
    "postgres:19.0-alpine@sha256:6b82e2d3451fb17269ec8993e3aaad8e02f8d729c8c207a0a3cb83a3e938b6b8"

  private val Template = "invoicing_template"

  // Docker opens the port to the local network, so the password is a random one.
  private lazy val container: PostgreSQLContainer = {
    val started = PostgreSQLContainer(
      DockerImageName.parse(Image).asCompatibleSubstituteFor("postgres")
    )
    started.withPassword(UUID.randomUUID().toString): Unit
    started.setCommand("postgres", "-c", "max_connections=300", "-c", "fsync=off")
    started.start()
    execute(started, started.getDatabaseName, s"CREATE DATABASE $Template")
    // Twice: the file says that it can be run again on an existing database.
    execute(started, Template, schema)
    execute(started, Template, schema)
    execute(
      started,
      started.getDatabaseName,
      s"ALTER DATABASE $Template WITH ALLOW_CONNECTIONS false"
    )
    started
  }

  private def schema: String =
    Using.resource(Source.fromResource("db/schema.sql"))(_.mkString)

  private def execute(on: PostgreSQLContainer, database: String, sql: String): Unit =
    Using.resource(
      DriverManager.getConnection(
        s"jdbc:postgresql://${on.getHost}:${on.getMappedPort(5432)}/$database",
        on.getUsername,
        on.getPassword
      )
    )(connection => Using.resource(connection.createStatement())(_.execute(sql)): Unit)

  /**
    * Start the container before the first test, so that its start doesn't count towards the test's
    * time limit.
    */
  def start: IO[Unit] = IO.blocking(container: Unit)

  /**
    * A new database, dropped afterwards, and a pool of connections made by the application's own
    * code.
    */
  def pool: Resource[IO, Resource[IO, Session[IO]]] =
    for {
      name <- Resource.eval(IO(s"test_${UUID.randomUUID().toString.replace("-", "")}"))
      _    <- Resource.make(admin(s"CREATE DATABASE $name TEMPLATE $Template"))(_ =>
             admin(s"DROP DATABASE $name WITH (FORCE)")
           )
      config <- Resource.eval(
                  IO.blocking(
                    DbConfig(
                      host = container.getHost,
                      port = container.getMappedPort(5432),
                      user = container.getUsername,
                      password = Some(container.getPassword),
                      database = name,
                      poolMax = 8
                    )
                  )
                )
      sessions <- Database.pool[IO](config)
    } yield sessions

  private def admin(sql: String): IO[Unit] =
    IO.blocking(execute(container, container.getDatabaseName, sql))

}
