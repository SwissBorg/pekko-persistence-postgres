package org.apache.pekko.persistence.postgres.db

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.sql.SQLException

class DbErrorsTest extends AnyFlatSpec with Matchers {

  private def failure(state: String) = new SQLException("failed", state)

  "A failure" should "replace the connection when the connection itself failed" in {
    // connection exceptions, the AWS JDBC wrapper's failovers, a backend terminated or the server shutting down
    for (state <- List("08006", "08001", "08S02", "08007", "57P01", "57P02", "57P03", null))
      withClue(String.valueOf(state))(DbErrors.mustReplaceConnection(failure(state)) shouldBe true)
  }

  it should "keep the connection when only the statement failed" in {
    // a statement timeout or a cancel (57014), a unique violation, a serialization failure, a bad value
    for (state <- List("57014", "23505", "40001", "22P02"))
      withClue(state)(DbErrors.mustReplaceConnection(failure(state)) shouldBe false)
  }

  "A statement timeout or cancel" should "be told apart from the other failures of class 57" in {
    DbErrors.isQueryCanceled(failure("57014")) shouldBe true
    for (state <- List("57P01", "08006", "23505", null))
      withClue(String.valueOf(state))(DbErrors.isQueryCanceled(failure(state)) shouldBe false)
    DbErrors.isQueryCanceled(new RuntimeException("not SQL")) shouldBe false
  }
}
