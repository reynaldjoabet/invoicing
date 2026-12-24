package invoicing

import scala.concurrent.duration.*

import cats.effect.IO

import invoicing.db.TestDatabase
import munit.CatsEffectSuite

abstract class PostgresSuite extends CatsEffectSuite {

  override def munitIOTimeout: Duration = 60.seconds

  private val database = ResourceSuiteLocalFixture(
    "database",
    cats.effect.Resource.eval(TestDatabase.start)
  )

  override def munitFixtures: Seq[munit.AnyFixture[?]] = List(database)

  def withApp(body: TestApp => IO[Unit]): IO[Unit] = TestApp.make().use(body)

}
