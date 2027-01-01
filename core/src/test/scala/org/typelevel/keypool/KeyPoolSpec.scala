/*
 * Copyright (c) 2019 Typelevel
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of
 * this software and associated documentation files (the "Software"), to deal in
 * the Software without restriction, including without limitation the rights to
 * use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of
 * the Software, and to permit persons to whom the Software is furnished to do so,
 * subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS
 * FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR
 * COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER
 * IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN
 * CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */

package org.typelevel.keypool

import cats.effect.*
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import munit.CatsEffectSuite

import scala.concurrent.TimeoutException
import scala.concurrent.duration.*

class KeyPoolSpec extends CatsEffectSuite {
  test("Keep Resources marked to be kept") {
    KeyPool
      .Builder(
        (i: Int) => Ref.of[IO, Int](i),
        nothing
      )
      .withDefaultReuseState(Reusable.Reuse)
      .withIdleTimeAllowedInPool(Duration.Inf)
      .withMaxPerKey(Function.const(10))
      .withMaxTotal(10)
      .withOnReaperException((_: Throwable) => IO.unit)
      .build
      .use(k =>
        k.take(1)
          .use(_ => IO.unit) >>
          k.state.map(_._1)
      )
      .map(a => assert(a === 1))
  }

  test("Delete Resources marked to be deleted") {
    KeyPool
      .Builder(
        (i: Int) => Ref.of[IO, Int](i),
        nothing
      )
      .withDefaultReuseState(Reusable.DontReuse)
      .withIdleTimeAllowedInPool(Duration.Inf)
      .withMaxPerKey(Function.const(10))
      .withMaxTotal(10)
      .withOnReaperException((_: Throwable) => IO.unit)
      .build
      .use(k =>
        k.take(1)
          .use(_ => IO.unit) >>
          k.state.map(_._1)
      )
      .map(a => assert(a === 0))
  }

  test("Delete Resource when pool is full") {
    KeyPool
      .Builder(
        (i: Int) => Ref.of[IO, Int](i),
        nothing
      )
      .withDefaultReuseState(Reusable.Reuse)
      .withIdleTimeAllowedInPool(Duration.Inf)
      .withMaxPerKey(Function.const(1))
      .withMaxTotal(1)
      .withOnReaperException((_: Throwable) => IO.unit)
      .build
      .use { k =>
        val action = k
          .take(1)
          .use(_ => IO.unit)

        (action, action).parMapN { case (_, _) => IO.unit } >>
          k.state.map(_._1)
      }
      .map(a => assert(a === 1))
  }

  test("Used Resource Cleaned Up By Reaper") {
    def program(ref: Ref[IO, Int]) =
      TestControl.executeEmbed(
        KeyPool
          .Builder(
            (i: Int) => Ref.of[IO, Int](i),
            nothing
          )
          .withDefaultReuseState(Reusable.Reuse)
          .withIdleTimeAllowedInPool(Duration.Zero)
          .withMaxPerKey(Function.const(1))
          .withMaxTotal(1)
          .withOnReaperException(_ => IO.unit)
          .build
          .use(k =>
            for {
              _ <- k
                .take(1)
                .use(_ => IO.unit)
              _ <- k.state.map(_._1).flatMap(i => ref.set(i))
              _ <- Temporal[IO].sleep(6.second)
              _ <- k.state.map(_._1).flatMap(i => ref.set(i))
            } yield ()
          )
      )

    for {
      ref <- Ref.of[IO, Int](-1)
      _ <- program(ref)
      result <- ref.get
    } yield assert(result === 0)
  }

  test("Used Resource Not Cleaned Up if Idle Time has not expired") {
    TestControl
      .executeEmbed {
        KeyPool
          .Builder(
            (i: Int) => Ref.of[IO, Int](i),
            nothing
          )
          .withDefaultReuseState(Reusable.Reuse)
          .withIdleTimeAllowedInPool(30.seconds)
          .withMaxPerKey(Function.const(1))
          .withMaxTotal(1)
          .withOnReaperException((_: Throwable) => IO.unit)
          .build
          .use { k =>
            val action = k
              .take(1)
              .use(_ => IO.unit)
            for {
              _ <- action
              init <- k.state.map(_._1)
              _ <- Temporal[IO].sleep(6.seconds)
              later <- k.state.map(_._1)
            } yield (init, later)
          }
      }
      .assertEquals((1, 1))
  }

  test("Used resource not cleaned up if idle time expired but eviction hasn't run") {
    TestControl
      .executeEmbed {
        KeyPool
          .Builder(
            (i: Int) => Ref.of[IO, Int](i),
            nothing
          )
          .withDefaultReuseState(Reusable.Reuse)
          .withIdleTimeAllowedInPool(5.seconds)
          .withDurationBetweenEvictionRuns(7.seconds)
          .withMaxPerKey(Function.const(1))
          .withMaxTotal(1)
          .withOnReaperException((_: Throwable) => IO.unit)
          .build
          .use { k =>
            val action = k
              .take(1)
              .use(_ => IO.unit)
            for {
              _ <- action
              init <- k.state.map(_._1)
              _ <- Temporal[IO].sleep(6.seconds)
              later <- k.state.map(_._1)
            } yield (init, later)
          }
      }
      .assertEquals((1, 1))
  }

  test("Used resource not cleaned up if idle time expired but eviction is disabled") {
    TestControl
      .executeEmbed {
        KeyPool
          .Builder(
            (i: Int) => Ref.of[IO, Int](i),
            nothing
          )
          .withDefaultReuseState(Reusable.Reuse)
          .withIdleTimeAllowedInPool(5.seconds)
          .withDurationBetweenEvictionRuns((-1).seconds)
          .withMaxPerKey(Function.const(1))
          .withMaxTotal(1)
          .withOnReaperException((_: Throwable) => IO.unit)
          .build
          .use { k =>
            val action = k
              .take(1)
              .use(_ => IO.unit)
            for {
              _ <- action
              init <- k.state.map(_._1)
              _ <- Temporal[IO].sleep(6.seconds)
              later <- k.state.map(_._1)
            } yield (init, later)
          }
      }
      .assertEquals((1, 1))
  }

  test("maxTotal limits checked-out resources but not idle ones") {
    val MaxTotal = 17
    val CountB = 11 // should be less than MaxTotal
    val MaxIdle = MaxTotal + CountB // should be greater than MaxTotal
    val CheckOutTimeout = 5.second

    TestControl
      .executeEmbed {
        KeyPool
          .Builder((_: String) => Resource.unit[IO])
          .withMaxTotal(MaxTotal)
          .withMaxIdle(MaxIdle)
          .withIdleTimeAllowedInPool(Duration.Inf)
          .build
          .use { pool =>
            for {
              // all MaxTotal resources are checked out at once, so the pool is exhausted
              exhausted <- pool.take("A").replicateA(MaxTotal).use { _ =>
                for {
                  failedAttempt <- pool.take("A").use_.timeout(CheckOutTimeout).attempt
                  state <- pool.state // no idle resources at this point - checked out only
                } yield (failedAttempt, state)
              }
              state2 <- pool.state // all returned resources become idle
              // would deadlock if the permits were not released by the previous step
              state3 <- pool.take("B").replicateA(CountB).use { _ =>
                // idle resources of "A" can't be reused for "B"
                pool.state // "A" resources are still idle, "B" ones are checked out
              }
              state4 <- pool.state // idle resources of both keys together exceed MaxTotal
            } yield (exhausted, state2, state3, state4)
          }
      }
      .map { case ((failedAttempt, state1), state2, state3, state4) =>
        assertMatches(failedAttempt) { case Left(ex: TimeoutException) =>
          ex.getMessage == CheckOutTimeout.toString()
        }
        // state1 shows no idle resources
        assertEquals(state1, (0, Map.empty[String, Int]))
        // state2 shows all MaxTotal resources of "A" idle
        assertEquals(state2, (MaxTotal, Map("A" -> MaxTotal)))
        // state3 shows that only the idle resources of "A" are counted
        assertEquals(state3, (MaxTotal, Map("A" -> MaxTotal)))
        // state4 shows MaxTotal idle resources of "A" plus CountB of "B": idle resources are not
        // limited by MaxTotal
        assertEquals(state4, (MaxTotal + CountB, Map("A" -> MaxTotal, "B" -> CountB)))
      }
  }

  test("maxPerKey limits idle resources only") {
    TestControl
      .executeEmbed {
        KeyPool
          .Builder((_: String) => Resource.unit[IO])
          .withIdleTimeAllowedInPool(Duration.Inf)
          .withMaxPerKey(Function.const(2))
          .withMaxTotal(10)
          .build
          .use { pool =>
            // "A" is checked out once, "B" twice, "C" three times and "D" four times
            val keys = "A" :: List.fill(2)("B") ::: List.fill(3)("C") ::: List.fill(4)("D")

            for {
              // maxPerKey does not limit checked-out resources: all ten are taken at once, including
              // three for "C" and four for "D" (otherwise the last take would block and TestControl
              // would report a deadlock)
              checkedOut <- keys.traverse(pool.take).use { managed =>
                pool.state.map(state => (managed.map(_.isReused), state))
              }
              // maxPerKey limits idle resources: "C" and "D" keep only two resources each once they
              // are returned
              idle <- pool.state
            } yield (checkedOut, idle)
          }
      }
      .map { case (checkedOut, idle) =>
        // All ten are newly created and checked out, so none is idle (`state` counts idle ones only).
        assertEquals(checkedOut, (List.fill(10)(false), (0, Map.empty[String, Int])))
        // Seven of the ten returned resources stay idle: "C" and "D" are capped at two by `maxPerKey`.
        assertEquals(idle, (7, Map("A" -> 1, "B" -> 2, "C" -> 2, "D" -> 2)))
      }
  }

  test("requests served in FIFO order by default") {
    TestControl.executeEmbed {
      KeyPool
        .Builder(
          (i: Int) => Ref.of[IO, Int](i),
          nothing
        )
        .withMaxTotal(1)
        .build
        .use { pool =>
          for {
            ref <- IO.ref(List.empty[Int])
            f1 <- reqAction(pool, ref, 1).start <* IO.sleep(1.milli)
            f2 <- reqAction(pool, ref, 2).start <* IO.sleep(1.milli)
            f3 <- reqAction(pool, ref, 3).start <* IO.sleep(1.milli)
            f4 <- reqAction(pool, ref, 4).start <* IO.sleep(1.milli)
            _ <- f1.cancel
            _ <- f2.join *> f3.join *> f4.join
            order <- ref.get
          } yield assertEquals(order, List(1, 2, 3, 4))
        }
    }
  }

  test("requests served in LIFO order if fairness is false") {
    TestControl.executeEmbed {
      KeyPool
        .Builder(
          (i: Int) => Ref.of[IO, Int](i),
          nothing
        )
        .withMaxTotal(1)
        .withFairness(Fairness.Lifo)
        .build
        .use { pool =>
          for {
            ref <- IO.ref(List.empty[Int])
            f1 <- reqAction(pool, ref, 1).start <* IO.sleep(1.milli)
            f2 <- reqAction(pool, ref, 2).start <* IO.sleep(1.milli)
            f3 <- reqAction(pool, ref, 3).start <* IO.sleep(1.milli)
            f4 <- reqAction(pool, ref, 4).start <* IO.sleep(1.milli)
            _ <- f1.cancel
            _ <- f2.join *> f3.join *> f4.join
            order <- ref.get
          } yield assertEquals(order, List(1, 4, 3, 2))
        }
    }
  }

  test("Maximum lifetime is not reset by reuse") {
    TestControl.executeEmbed {
      for {
        destroyed <- IO.ref(0)
        result <- KeyPool
          .Builder((_: Unit) => Resource.make(IO.unit)(_ => destroyed.update(_ + 1)))
          .withIdleTimeAllowedInPool(Duration.Inf)
          .withMaxLifetime(5.seconds)
          .withDurationBetweenEvictionRuns(Duration.Inf)
          .withMaxTotal(1)
          .build
          .use { pool =>
            for {
              _ <- pool.take(()).use_
              _ <- IO.sleep(4.seconds)
              reused <- pool.take(()).use(m => IO.pure(m.isReused))
              _ <- IO.sleep(1.second)
              fresh <- pool.take(()).use(m => IO.pure(!m.isReused))
            } yield (reused, fresh)
          }
        count <- destroyed.get
      } yield {
        assertEquals(result, (true, true))
        assertEquals(count, 2)
      }
    }
  }

  test("Maximum lifetime does not interrupt checked-out resources") {
    TestControl.executeEmbed {
      for {
        destroyed <- IO.ref(0)
        result <- KeyPool
          .Builder((_: Unit) => Resource.make(IO.unit)(_ => destroyed.update(_ + 1)))
          .withIdleTimeAllowedInPool(Duration.Inf)
          .withMaxLifetime(5.seconds)
          .withDurationBetweenEvictionRuns(1.second)
          .build
          .use { pool =>
            for {
              duringUse <- pool.take(()).use(_ => IO.sleep(6500.millis) >> destroyed.get)
              afterUse <- destroyed.get
              state <- pool.state
              fresh <- pool.take(()).use(m => IO.pure(!m.isReused))
            } yield {
              assertEquals(duringUse, 0)
              assertEquals(afterUse, 1)
              assertEquals(state, (0, Map.empty[Unit, Int]))
              assert(fresh)
            }
          }
      } yield result
    }
  }

  test("An expired return leaves idle capacity for a younger resource") {
    TestControl.executeEmbed {
      KeyPool
        .Builder((_: Unit) => Resource.unit[IO])
        .withMaxLifetime(5.seconds)
        .withDurationBetweenEvictionRuns(Duration.Inf)
        .withMaxIdle(1)
        .build
        .use { pool =>
          for {
            releaseYounger <- pool.take(()).use { _ =>
              for {
                _ <- IO.sleep(4.seconds)
                younger <- pool.take(()).allocated
                _ <- IO.sleep(1.second)
              } yield younger._2
            }
            _ <- releaseYounger
            reused <- pool.take(()).use(m => IO.pure(m.isReused))
          } yield assert(reused)
        }
    }
  }

  test("Resources have no maximum lifetime by default") {
    TestControl.executeEmbed {
      KeyPool
        .Builder((_: Unit) => Resource.unit[IO])
        .withIdleTimeAllowedInPool(Duration.Inf)
        .build
        .use { pool =>
          for {
            _ <- pool.take(()).use_
            _ <- IO.sleep(1.day)
            _ <- pool.take(()).use(m => IO(assert(m.isReused)))
          } yield ()
        }
    }
  }

  test("Checkout skips multiple expired resources and releases each once") {
    TestControl.executeEmbed {
      for {
        destroyed <- IO.ref(0)
        result <- KeyPool
          .Builder((_: Unit) => Resource.make(IO.unit)(_ => destroyed.update(_ + 1)))
          .withMaxLifetime(5.seconds)
          .withDurationBetweenEvictionRuns(Duration.Inf)
          .build
          .use { pool =>
            for {
              _ <- pool.take(()).replicateA(3).use_
              _ <- IO.sleep(5.seconds)
              fresh <- pool.take(()).use(m => IO.pure(!m.isReused))
            } yield fresh
          }
        total <- destroyed.get
      } yield {
        assert(result)
        assertEquals(total, 4)
      }
    }
  }

  test("Checkout queues expired resources, closes overflow inline, and drains on shutdown") {
    TestControl.executeEmbed {
      for {
        created <- IO.ref(0)
        finalized <- IO.ref(List.empty[Int])
        closingExpired <- IO.deferred[Unit]
        allowClose <- IO.deferred[Unit]
        closingReplacement <- IO.deferred[Unit]
        poolClosed <- IO.deferred[Unit]
        runPool = KeyPool
          .Builder((_: Unit) =>
            Resource.make(created.updateAndGet(_ + 1)) { id =>
              val close = id match {
                case 1 => closingExpired.complete(()) >> allowClose.get
                case 4 => closingReplacement.complete(()).void
                case _ => IO.unit
              }
              close >> finalized.update(id :: _)
            }
          )
          .withMaxLifetime(5.seconds)
          .withDurationBetweenEvictionRuns(Duration.Inf)
          .withMaxIdle(1)
          .withMaxTotal(1)
          .build
          .use { pool =>
            for {
              _ <- pool.take(()).use_
              _ <- List(2, 3, 4).traverse_ { expected =>
                IO.sleep(5.seconds) >> pool.take(()).use(m => IO(assertEquals(m.value, expected)))
              }
              closedInline <- finalized.get
            } yield assertEquals(closedInline, List(3))
          } >> poolClosed.complete(()).void
        fiber <- runPool.start
        _ <- closingExpired.get
        _ <- closingReplacement.get
        _ <- IO.sleep(1.second)
        beforeClose <- poolClosed.tryGet
        _ <- allowClose.complete(())
        _ <- fiber.joinWithNever
        ids <- finalized.get
      } yield {
        assertEquals(beforeClose, None)
        assertEquals(ids.sorted, List(1, 2, 3, 4))
      }
    }
  }

  test("Reaper removes resources at their maximum lifetime") {
    TestControl.executeEmbed {
      List(Duration.Inf, 1.day).traverse_ { idleTime =>
        for {
          destroyed <- IO.ref(0)
          _ <- KeyPool
            .Builder((_: Unit) => Resource.make(IO.unit)(_ => destroyed.update(_ + 1)))
            .withIdleTimeAllowedInPool(idleTime)
            .withMaxLifetime(5.seconds)
            .withDurationBetweenEvictionRuns(1.second)
            .build
            .use { pool =>
              for {
                _ <- pool.take(()).use_
                _ <- IO.sleep(4500.millis)
                beforeExpiry <- pool.state
                beforeDestroyed <- destroyed.get
                _ <- IO.sleep(1.second)
                afterExpiry <- pool.state
                afterDestroyed <- destroyed.get
              } yield {
                assertEquals(beforeExpiry, (1, Map(() -> 1)))
                assertEquals(beforeDestroyed, 0)
                assertEquals(afterExpiry, (0, Map.empty[Unit, Int]))
                assertEquals(afterDestroyed, 1)
              }
            }
          total <- destroyed.get
        } yield assertEquals(total, 1)
      }
    }
  }

  test("Reaper finds expired resources behind younger resources") {
    TestControl.executeEmbed {
      for {
        created <- IO.ref(0)
        destroyed <- IO.ref(List.empty[Int])
        result <- KeyPool
          .Builder((_: Unit) =>
            Resource.make(created.modify(i => (i + 1, i + 1)))(id => destroyed.update(_ :+ id))
          )
          .withIdleTimeAllowedInPool(Duration.Inf)
          .withMaxLifetime(5.seconds)
          .withDurationBetweenEvictionRuns(1.second)
          .build
          .use { pool =>
            for {
              older <- pool.take(()).allocated
              _ <- IO.sleep(2.seconds)
              younger <- pool.take(()).replicateA(2).allocated
              _ <- older._2
              _ <- younger._2
              _ <- IO.sleep(4500.millis)
              state <- pool.state
              ids <- destroyed.get
              reused <- pool.take(()).replicateA(2).use { resources =>
                IO.pure(resources.forall(r => r.isReused && r.value != older._1.value))
              }
            } yield (state, ids, reused)
          }
        allDestroyed <- destroyed.get
      } yield {
        assertEquals(result, ((2, Map(() -> 2)), List(1), true))
        assertEquals(allDestroyed.sorted, List(1, 2, 3))
      }
    }
  }

  test("Disabling the reaper keeps lifetime expiry on checkout") {
    TestControl.executeEmbed {
      List(Duration.Inf, (-1).second).traverse_ { interval =>
        for {
          destroyed <- IO.ref(0)
          _ <- KeyPool
            .Builder((_: Unit) => Resource.make(IO.unit)(_ => destroyed.update(_ + 1)))
            .withIdleTimeAllowedInPool(Duration.Inf)
            .withMaxLifetime(5.seconds)
            .withDurationBetweenEvictionRuns(interval)
            .build
            .use { pool =>
              for {
                _ <- pool.take(()).use_
                _ <- IO.sleep(6.seconds)
                state <- pool.state
                beforeDestroyed <- destroyed.get
                fresh <- pool.take(()).use(m => IO.pure(!m.isReused))
              } yield {
                assertEquals(state, (1, Map(() -> 1)))
                assertEquals(beforeDestroyed, 0)
                assert(fresh)
              }
            }
          afterShutdown <- destroyed.get
          _ <- IO(assertEquals(afterShutdown, 2))
        } yield ()
      }
    }
  }

  private def reqAction(
      pool: KeyPool[IO, Int, Ref[IO, Int]],
      ref: Ref[IO, List[Int]],
      id: Int
  ) =
    if (id == 1)
      pool.take(1).use(_ => ref.update(l => l :+ id) *> IO.never)
    else
      pool.take(1).use(_ => ref.update(l => l :+ id))

  private def nothing(ref: Ref[IO, Int]): IO[Unit] =
    ref.get.void

  test("Acquiring from pool is cancelable") {
    TestControl.executeEmbed {
      KeyPool.Builder((_: Unit) => Resource.eval(IO.never[Unit])).build.use { pool =>
        pool.take(()).use_.timeoutTo(1.second, IO.unit)
      }
    }
  }

}
