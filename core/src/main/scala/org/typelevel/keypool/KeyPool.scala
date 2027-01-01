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

import cats._
import cats.effect.kernel._
import cats.effect.kernel.syntax.spawn._
import cats.effect.std.{Queue, Semaphore}
import cats.syntax.all._
import scala.concurrent.duration._
import org.typelevel.keypool.internal._
import cats.effect.kernel.Resource.ExitCase

/**
 * This pools internal guarantees are that the max number of values are in the pool at any time, not
 * maximum number of operations. To do the latter application level bounds should be used.
 *
 * A background reaper thread is kept alive for the length of the key pool's life.
 *
 * When resources are taken from the pool they are received as a [[Managed]]. This [[Managed]] has a
 * `Ref` to a [[Reusable]] which indicates whether the pool can reuse the resource.
 *
 * Unlike [[Pool]], which is a single-key convenience wrapper, `KeyPool` partitions resources by a
 * user-provided key type `A` and limits idle resources per key. Checked-out resources are limited
 * only globally.
 *
 * @see
 *   [[Pool]]
 */
trait KeyPool[F[_], A, B] {

  /**
   * Take a [[Managed]] from the Pool. For the lifetime of this resource this is exclusively
   * available to this key.
   *
   * At the end of the resource lifetime the state of the resource controls whether it is submitted
   * back to the pool or removed.
   */
  def take(k: A): Resource[F, Managed[F, B]]

  /**
   * The current number of idle resources in the pool.
   *
   * The left value is the total number of idle resources across all keys, and the right is a map
   * from each key to its number of idle resources (keys without idle resources are absent).
   * Resources that are currently checked out with `take` are not included.
   */
  def state: F[(Int, Map[A, Int])]
}

object KeyPool {

  private[keypool] final case class PooledResource[F[_], B](
      value: B,
      destroy: ExitCase => F[Unit],
      createdAt: FiniteDuration
  ) {
    def lifetimeExpired(now: FiniteDuration, lifetime: Duration): Boolean =
      lifetime match {
        case finite: FiniteDuration => now - createdAt >= finite
        case _ => false
      }
  }

  private[keypool] final class KeyPoolConcrete[F[_]: Temporal, A, B] private[keypool] (
      private[keypool] val kpRes: A => Resource[F, B],
      private[keypool] val kpDefaultReuseState: Reusable,
      private[keypool] val kpMaxPerKey: A => Int,
      private[keypool] val kpMaxIdle: Int,
      private[keypool] val kpMaxTotal: Int,
      private[keypool] val kpMaxTotalSem: RequestSemaphore[F],
      private[keypool] val kpVar: Ref[F, PoolMap[A, PooledResource[F, B]]],
      private[keypool] val kpMetrics: Metrics[F],
      private[keypool] val kpMaxLifetime: Duration,
      private[keypool] val kpSubmitCleanup: F[Unit] => F[Unit]
  ) extends KeyPool[F, A, B] {

    def take(k: A): Resource[F, Managed[F, B]] =
      KeyPool.take(this, k)

    def state: F[(Int, Map[A, Int])] =
      KeyPool.state(kpVar)
  }

  //
  // Instances
  //
  implicit def keypoolFunctor[F[_], Z]: Functor[KeyPool[F, Z, *]] =
    new KPFunctor[F, Z]

  private class KPFunctor[F[_], Z] extends Functor[KeyPool[F, Z, *]] {
    override def map[A, B](fa: KeyPool[F, Z, A])(f: A => B): KeyPool[F, Z, B] =
      new KeyPool[F, Z, B] {
        def take(k: Z): Resource[F, Managed[F, B]] =
          fa.take(k).map(_.map(f))
        def state: F[(Int, Map[Z, Int])] = fa.state
      }
  }

  // Instance Is an AlleyCat Due to Map Functor instance
  // Must Explicitly Import
  def keypoolInvariant[F[_]: Functor, Z]: Invariant[KeyPool[F, *, Z]] =
    new KPInvariant[F, Z]

  private class KPInvariant[F[_]: Functor, Z] extends Invariant[KeyPool[F, *, Z]] {
    override def imap[A, B](fa: KeyPool[F, A, Z])(f: A => B)(g: B => A): KeyPool[F, B, Z] =
      new KeyPool[F, B, Z] {
        def take(k: B): Resource[F, Managed[F, Z]] =
          fa.take(g(k))
        def state: F[(Int, Map[B, Int])] = fa.state.map { case (total, m) =>
          (total, m.map { case (a, i) => (f(a), i) })
        }
      }
  }

  // Internal Helpers

  private def checkoutCleanup[F[_]: Temporal](capacity: Int): Resource[F, F[Unit] => F[Unit]] =
    for {
      queue <- Resource.eval(Queue.bounded[F, Option[F[Unit]]](capacity))
      lock <- Resource.eval(Semaphore[F](1))
      closed <- Resource.eval(Ref[F].of(false))
      _ <- {
        def run: F[Unit] = queue.take.flatMap {
          case Some(cleanup) => cleanup.attempt.void >> run
          case None => Temporal[F].unit
        }

        Resource.make(Temporal[F].start(Temporal[F].uncancelable(_ => run))) { worker =>
          // Serialize shutdown with submissions so the stop marker follows every accepted job.
          lock.permit.surround(closed.set(true)) >> queue.offer(None) >> worker.join.void
        }
      }
    } yield { (cleanup: F[Unit]) =>
      lock.permit
        .surround(
          closed.get
            .flatMap(isClosed => if (isClosed) false.pure[F] else queue.tryOffer(Some(cleanup)))
        )
        .flatMap(accepted => if (accepted) Temporal[F].unit else cleanup.attempt.void)
    }

  /**
   * Make a 'KeyPool' inactive and destroy all idle resources.
   */
  private[keypool] def destroy[F[_]: MonadThrow, A, B](
      kpVar: Ref[F, PoolMap[A, PooledResource[F, B]]],
      exit: ExitCase,
      metrics: Metrics[F]
  ): F[Unit] =
    for {
      m <- kpVar.getAndSet(PoolMap.closed[A, PooledResource[F, B]])
      _ <- m match {
        case PoolClosed() => Applicative[F].unit
        case PoolOpen(_, m2) =>
          m2.toList.traverse_ { case (_, pl) =>
            pl.toList
              .traverse_ { case (_, r) =>
                metrics.idleDec >>
                  metrics.resourceDestroyed(Metrics.DestructionReason.PoolClosed) >>
                  r.destroy(exit).attempt.void
              }
          }
      }
    } yield ()

  /**
   * Run a reaper thread, which will destroy old resources. It will stop running once our pool
   * switches to PoolClosed.
   */
  private[keypool] def reap[F[_], A, B](
      idleTimeAllowedInPool: Duration,
      maxLifetime: Duration,
      durationBetweenEvictionRuns: FiniteDuration,
      kpVar: Ref[F, PoolMap[A, PooledResource[F, B]]],
      metrics: Metrics[F],
      onReaperException: Throwable => F[Unit]
  )(implicit F: Temporal[F]): F[Unit] = {
    // We are going to do non-referentially transparent things as we may be waiting for our modification to go through
    // which may change the state depending on when the modification block is running atomically at the moment
    def findStale(
        now: FiniteDuration,
        idleCount: Int,
        m: Map[A, PoolList[PooledResource[F, B]]]
    ): (PoolMap[A, PooledResource[F, B]], List[(A, PooledResource[F, B])]) = {
      val isNotStale: ((FiniteDuration, PooledResource[F, B])) => Boolean = {
        case (time, resource) =>
          val idleExpired = idleTimeAllowedInPool match {
            case finite: FiniteDuration => now - time > 0.seconds.max(finite)
            case _ => false
          }
          !idleExpired && !resource.lifetimeExpired(now, maxLifetime)
      }

      // Probably a more idiomatic way to do this in scala
      // ([(key, PoolList resource)] -> [(key, PoolList resource)]) ->
      // ([resource] -> [resource]) ->
      // [(key, PoolList resource)] ->
      // (Map key (PoolList resource), [resource])
      @annotation.tailrec
      def findStale_(
          toKeep: List[(A, PoolList[PooledResource[F, B]])] => List[
            (A, PoolList[PooledResource[F, B]])
          ],
          toDestroy: List[(A, PooledResource[F, B])] => List[(A, PooledResource[F, B])],
          l: List[(A, PoolList[PooledResource[F, B]])]
      ): (Map[A, PoolList[PooledResource[F, B]]], List[(A, PooledResource[F, B])]) = {
        l match {
          case Nil => (toKeep(List.empty).toMap, toDestroy(List.empty))
          case (key, pList) :: rest =>
            // Creation order can differ from return order, so inspect every idle resource.
            val (notStale, stale) = pList.toList.partition(isNotStale)
            val toDestroy_ : List[(A, PooledResource[F, B])] => List[
              (A, PooledResource[F, B])
            ] = l => toDestroy(stale.map(t => key -> t._2) ++ l)
            val toKeep_ : List[(A, PoolList[PooledResource[F, B]])] => List[
              (A, PoolList[PooledResource[F, B]])
            ] =
              l =>
                PoolList.fromList(notStale) match {
                  case None => toKeep(l)
                  case Some(x) => toKeep((key, x) :: l)
                }
            findStale_(toKeep_, toDestroy_, rest)
        }
      }
      val (toKeep, toDestroy) = findStale_(identity, identity, m.toList)
      val idleCount_ = idleCount - toDestroy.length
      (PoolMap.open(idleCount_, toKeep), toDestroy)
    }

    val sleep = Temporal[F].sleep(durationBetweenEvictionRuns).void

    // Wait 5 Seconds
    def loop: F[Unit] = Temporal[F].monotonic
      .flatMap { now =>
        kpVar.tryModify {
          case p @ PoolClosed() => (p, F.unit)
          case p @ PoolOpen(idleCount, m) =>
            if (m.isEmpty)
              (p, F.unit) // Not worth it to introduce deadlock concerns when hot loop is 5 seconds
            else {
              val (m_, toDestroy) = findStale(now, idleCount, m)
              (
                m_,
                // Eviction releases idle resources with a successful exit case.
                toDestroy
                  .traverse_ { case (_, resource) =>
                    val reason =
                      if (resource.lifetimeExpired(now, maxLifetime))
                        Metrics.DestructionReason.LifetimeExpired
                      else Metrics.DestructionReason.IdleTimeout

                    for {
                      _ <- metrics.idleDec
                      _ <- metrics.resourceDestroyed(reason)
                      _ <- resource.destroy(ExitCase.Succeeded)
                    } yield ()
                  }
                  .attempt
                  .flatMap {
                    case Left(t) => onReaperException(t)
                    // .handleErrorWith(t => F.delay(t.printStackTrace())) // CHEATING?
                    case Right(()) => F.unit
                  }
              )
            }
        }
      }
      .flatMap {
        case Some(act) => act >> sleep >> loop
        case None => loop
      }

    loop
  }

  private[keypool] def state[F[_]: Functor, A, B](
      kpVar: Ref[F, PoolMap[A, PooledResource[F, B]]]
  ): F[(Int, Map[A, Int])] =
    kpVar.get.map {
      case PoolClosed() =>
        (0, Map.empty)

      case PoolOpen(idleCount, m) =>
        val modified = m.map { case (k, pl) =>
          pl match {
            case One(_, _) => (k, 1)
            case Cons(_, length, _, _) => (k, length)
          }
        }
        (idleCount, modified)
    }

  private[keypool] def put[F[_]: Temporal, A, B](
      kp: KeyPoolConcrete[F, A, B],
      k: A,
      r: PooledResource[F, B]
  ): ExitCase => F[Unit] = {
    def destroyFor(reason: Metrics.DestructionReason)(ec: ExitCase): F[Unit] =
      kp.kpMetrics.resourceDestroyed(reason) >> r.destroy(ec)
    def addToList[Z](
        now: FiniteDuration,
        maxCount: Int,
        x: Z,
        l: PoolList[Z]
    ): (PoolList[Z], Option[Z]) =
      if (maxCount <= 1) (l, Some(x))
      else {
        l match {
          case l @ One(_, _) => (Cons(x, 2, now, l), None)
          case l @ Cons(_, currCount, _, _) =>
            if (maxCount > currCount) (Cons(x, currCount + 1, now, l), None)
            else (l, Some(x))
        }
      }

    def go(
        now: FiniteDuration,
        pc: PoolMap[A, PooledResource[F, B]]
    ): (PoolMap[A, PooledResource[F, B]], ExitCase => F[Unit]) =
      pc match {
        case p @ PoolClosed() => (p, destroyFor(Metrics.DestructionReason.PoolClosed))
        case p @ PoolOpen(idleCount, m) =>
          if (r.lifetimeExpired(now, kp.kpMaxLifetime))
            (p, destroyFor(Metrics.DestructionReason.LifetimeExpired))
          else if (kp.kpMaxIdle == 0 || idleCount >= kp.kpMaxIdle)
            (p, destroyFor(Metrics.DestructionReason.MaxIdle))
          else
            m.get(k) match {
              case None =>
                val cnt_ = idleCount + 1
                val m_ = PoolMap.open(cnt_, m + (k -> One(r, now)))
                (m_, Function.const[F[Unit], ExitCase](kp.kpMetrics.idleInc))
              case Some(l) =>
                val (l_, mx) = addToList(now, kp.kpMaxPerKey(k), r, l)
                val cnt_ = idleCount + mx.fold(1)(_ => 0)
                val m_ = PoolMap.open(cnt_, m + (k -> l_))
                (
                  m_,
                  mx.fold((_: ExitCase) => kp.kpMetrics.idleInc)(_ =>
                    destroyFor(Metrics.DestructionReason.MaxPerKey)
                  )
                )
            }
      }

    (exit: ExitCase) =>
      Clock[F].monotonic.flatMap { now =>
        kp.kpVar.modify(pm => go(now, pm)).flatMap(_(exit))
      }
  }

  private[keypool] def take[F[_]: Temporal, A, B](
      kp: KeyPoolConcrete[F, A, B],
      k: A
  ): Resource[F, Managed[F, B]] = {
    def go(
        pm: PoolMap[A, PooledResource[F, B]]
    ): (PoolMap[A, PooledResource[F, B]], Option[PooledResource[F, B]]) =
      pm match {
        case p @ PoolClosed() => (p, None)
        case pOrig @ PoolOpen(idleCount, m) =>
          m.get(k) match {
            case None => (pOrig, None)
            case Some(One(a, _)) =>
              (PoolMap.open(idleCount - 1, m - k), Some(a))
            case Some(Cons(a, _, _, rest)) =>
              (PoolMap.open(idleCount - 1, m + (k -> rest)), Some(a))
          }
      }

    def allocateNew: F[PooledResource[F, B]] =
      kp.kpMetrics.createDuration
        .surround(
          for {
            valueDestroy <- kp.kpRes(k).allocatedCase
            createdAt <- Clock[F].monotonic
          } yield PooledResource(valueDestroy._1, valueDestroy._2, createdAt)
        )

    def acquire(poll: Poll[F]): F[(Boolean, PooledResource[F, B])] =
      kp.kpVar.modify(go).flatMap {
        case Some(resource) =>
          for {
            now <- Clock[F].monotonic
            result <-
              if (resource.lifetimeExpired(now, kp.kpMaxLifetime)) {
                val discard =
                  Temporal[F].guarantee(
                    kp.kpMetrics.resourceDestroyed(Metrics.DestructionReason.LifetimeExpired),
                    resource.destroy(ExitCase.Succeeded)
                  )

                Temporal[F].guarantee(kp.kpMetrics.idleDec, kp.kpSubmitCleanup(discard)) >> acquire(
                  poll
                )
              } else kp.kpMetrics.idleDec.as((true, resource))
          } yield result
        case None => poll(allocateNew).map((false, _))
      }

    for {
      acquisition <- kp.kpMetrics.acquire
      _ <- kp.kpMaxTotalSem.permit
      releasedState <- Resource.eval(Ref[F].of[Reusable](kp.kpDefaultReuseState))
      taken <- Resource.makeCaseFull[F, (Boolean, PooledResource[F, B])](acquire) {
        case ((_, resource), exitCase) =>
          for {
            reusable <- releasedState.get
            out <- reusable match {
              case Reusable.Reuse => put(kp, k, resource).apply(exitCase).attempt.void
              case Reusable.DontReuse =>
                kp.kpMetrics.resourceDestroyed(
                  Metrics.DestructionReason.NotReusable
                ) >> resource.destroy(exitCase).attempt.void
            }
          } yield out
      }
      _ <- Resource.eval(acquisition.complete)
      _ <- kp.kpMetrics.inUseCount
      _ <- kp.kpMetrics.useDuration
    } yield {
      val (reused, resource) = taken
      new Managed(resource.value, reused, releasedState)
    }
  }

  final class Builder[F[_]: Temporal, A, B] private[keypool] (
      val kpRes: A => Resource[F, B],
      val kpDefaultReuseState: Reusable,
      val idleTimeAllowedInPool: Duration,
      val maxLifetime: Duration,
      val durationBetweenEvictionRuns: Duration,
      val kpMaxPerKey: A => Int,
      val kpMaxIdle: Int,
      val kpMaxTotal: Int,
      val fairness: Fairness,
      val onReaperException: Throwable => F[Unit],
      val metricsProvider: Metrics.Provider[F]
  ) {
    private def copy(
        kpRes: A => Resource[F, B] = this.kpRes,
        kpDefaultReuseState: Reusable = this.kpDefaultReuseState,
        idleTimeAllowedInPool: Duration = this.idleTimeAllowedInPool,
        maxLifetime: Duration = this.maxLifetime,
        durationBetweenEvictionRuns: Duration = this.durationBetweenEvictionRuns,
        kpMaxPerKey: A => Int = this.kpMaxPerKey,
        kpMaxIdle: Int = this.kpMaxIdle,
        kpMaxTotal: Int = this.kpMaxTotal,
        fairness: Fairness = this.fairness,
        onReaperException: Throwable => F[Unit] = this.onReaperException,
        metricsProvider: Metrics.Provider[F] = this.metricsProvider
    ): Builder[F, A, B] = new Builder[F, A, B](
      kpRes,
      kpDefaultReuseState,
      idleTimeAllowedInPool,
      maxLifetime,
      durationBetweenEvictionRuns,
      kpMaxPerKey,
      kpMaxIdle,
      kpMaxTotal,
      fairness,
      onReaperException,
      metricsProvider
    )

    /**
     * Register a callback `f` to run after a new [[Managed]] item is created. Any error raised by
     * the callback is ignored, and the created item is returned unchanged.
     *
     * @note
     *   If multiple callbacks are registered, their execution order is not guaranteed and callers
     *   should not rely on any particular ordering.
     */
    def doOnCreate(f: B => F[Unit]): Builder[F, A, B] =
      copy(kpRes = { (k: A) => this.kpRes(k).flatMap(v => Resource.eval(f(v).voidError.as(v))) })

    /**
     * Register a callback `f` to run when a [[Managed]] item is about to be destroyed. Any error
     * raised by the callback is ignored, and the item will be destroyed regardless.
     *
     * @note
     *   If multiple callbacks are registered, their execution order is not guaranteed and callers
     *   should not rely on any particular ordering.
     */
    def doOnDestroy(f: B => F[Unit]): Builder[F, A, B] =
      copy(kpRes = { (k: A) =>
        this.kpRes(k).flatMap(v => Resource.make(Applicative[F].unit)(_ => f(v).voidError).as(v))
      })

    /**
     * Set the default [[Reusable]] state applied when resources are returned to the pool. This
     * default can be overridden per-resource via [[Managed.canBeReused]] from
     * [[KeyPool.take(k:A)* KeyPool.take]]. If not configured, the default is [[Reusable.Reuse]].
     *
     * @param defaultReuseState
     *   whether resources returned to the pool should be reused ([[Reusable.Reuse]]) or destroyed
     *   ([[Reusable.DontReuse]]) by default.
     */
    def withDefaultReuseState(defaultReuseState: Reusable): Builder[F, A, B] =
      copy(kpDefaultReuseState = defaultReuseState)

    /**
     * Set how long an idle resource is allowed to remain in the pool before it becomes eligible for
     * eviction. If not configured, the builder defaults to 30 seconds.
     *
     * @param duration
     *   maximum idle time allowed in the pool.
     */
    def withIdleTimeAllowedInPool(duration: Duration): Builder[F, A, B] =
      copy(idleTimeAllowedInPool = duration)

    /**
     * Set the maximum age of a resource, measured from completion of its creation. Expired
     * resources are discarded on checkout, on return, or during a reaper eviction run. Resources
     * already in use are allowed to finish. If not configured, resources have no maximum lifetime.
     * Checkout normally hands expired resources to a background worker. When the cleanup queue is
     * full, checkout closes the resource inline. Pool shutdown waits for queued closes.
     *
     * @param duration
     *   maximum resource age, or `Duration.Inf` for no limit. Non-positive durations disable reuse.
     */
    def withMaxLifetime(duration: Duration): Builder[F, A, B] =
      copy(maxLifetime = duration)

    /**
     * Set the interval between eviction runs of the pool reaper. If not configured, the builder
     * defaults to 5 seconds.
     *
     * @param duration
     *   time between successive eviction runs.
     */
    def withDurationBetweenEvictionRuns(duration: Duration): Builder[F, A, B] =
      copy(durationBetweenEvictionRuns = duration)

    /**
     * Set the maximum number of idle resources allowed per key. If not configured, the builder
     * defaults to 100.
     *
     * @param f
     *   function returning max idle count for a given key.
     */
    def withMaxPerKey(f: A => Int): Builder[F, A, B] =
      copy(kpMaxPerKey = f)

    /**
     * Set the maximum number of idle resources allowed across all keys. If not configured, the
     * builder defaults to 100.
     *
     * @param maxIdle
     *   maximum idle resources in the pool.
     */
    def withMaxIdle(maxIdle: Int): Builder[F, A, B] =
      copy(kpMaxIdle = maxIdle)

    /**
     * Set the maximum number of resources that can be checked out at the same time, across all
     * keys. Idle resources do not count against this limit (see [[withMaxIdle]]), so the pool can
     * hold up to `maxTotal + maxIdle` resources overall. If not configured, the builder defaults to
     * 100.
     *
     * @param total
     *   maximum number of resources checked out concurrently across all keys.
     */
    def withMaxTotal(total: Int): Builder[F, A, B] =
      copy(kpMaxTotal = total)

    /**
     * Set the [[Fairness]] policy for acquiring permits from the global semaphore controlling total
     * resources. If not configured, the builder defaults to [[Fairness.Fifo]].
     *
     * @param fairness
     *   fairness policy - [[Fairness.Fifo]] or [[Fairness.Lifo]].
     */
    def withFairness(fairness: Fairness): Builder[F, A, B] =
      copy(fairness = fairness)

    /**
     * Register a handler `f` invoked for any `Throwable` observed by the background reaper; it runs
     * when the reaper loop reports an error.
     *
     * The provided function is invoked with any `Throwable` observed in the reaper loop. If the
     * handler itself fails, that failure is swallowed and thereby ignored - the reaper will
     * continue running and may invoke the handler again for subsequent errors.
     */
    def withOnReaperException(f: Throwable => F[Unit]): Builder[F, A, B] =
      copy(onReaperException = f)

    def withMetricsProvider(metricsProvider: Metrics.Provider[F]): Builder[F, A, B] =
      copy(metricsProvider = metricsProvider)

    /**
     * Create a `KeyPool` wrapped in a `Resource`, initializing pool internals from the configured
     * builder parameters and defaults.
     */
    def build: Resource[F, KeyPool[F, A, B]] = {
      def keepRunning[Z](fa: F[Z]): F[Z] =
        fa.onError { case e => onReaperException(e) }.attempt >> keepRunning(fa)
      for {
        kpMetrics <- Resource.eval(metricsProvider.get)
        submitCleanup <-
          if (maxLifetime.isFinite && kpMaxIdle > 0) checkoutCleanup[F](kpMaxIdle)
          else Resource.pure[F, F[Unit] => F[Unit]](_.attempt.void)
        kpVar <- Resource.makeCase(
          Ref[F].of[PoolMap[A, PooledResource[F, B]]](
            PoolMap.open(0, Map.empty[A, PoolList[PooledResource[F, B]]])
          )
        )((kpVar, exit) => KeyPool.destroy(kpVar, exit, kpMetrics))
        kpMaxTotalSem <- Resource.eval(RequestSemaphore[F](fairness, kpMaxTotal))
        _ <- durationBetweenEvictionRuns match {
          case fdE: FiniteDuration
              if fdE >= 0.seconds && (idleTimeAllowedInPool.isFinite || maxLifetime.isFinite) =>
            keepRunning(
              KeyPool.reap(
                idleTimeAllowedInPool,
                maxLifetime,
                fdE,
                kpVar,
                kpMetrics,
                onReaperException
              )
            ).background.void
          case _ =>
            Applicative[Resource[F, *]].unit
        }
      } yield new KeyPool.KeyPoolConcrete(
        kpRes,
        kpDefaultReuseState,
        kpMaxPerKey,
        kpMaxIdle,
        kpMaxTotal,
        kpMaxTotalSem,
        kpVar,
        kpMetrics,
        maxLifetime,
        submitCleanup
      )
    }

  }

  object Builder {

    /**
     * Create a new `Builder` for a `KeyPool` from a `Resource` that produces values stored in the
     * pool.
     */
    def apply[F[_]: Temporal, A, B](
        res: A => Resource[F, B]
    ): Builder[F, A, B] = new Builder[F, A, B](
      res,
      Defaults.defaultReuseState,
      Defaults.idleTimeAllowedInPool,
      Defaults.maxLifetime,
      Defaults.durationBetweenEvictionRuns,
      Defaults.maxPerKey,
      Defaults.maxIdle,
      Defaults.maxTotal,
      Defaults.fairness,
      Defaults.onReaperException[F],
      Defaults.metricsProvider
    )

    /**
     * Convenience constructor that accepts `create` and `destroy` functions and builds a `Resource`
     * internally.
     */
    def apply[F[_]: Temporal, A, B](
        create: A => F[B],
        destroy: B => F[Unit]
    ): Builder[F, A, B] =
      apply(a => Resource.make(create(a))(destroy))

    private object Defaults {
      val defaultReuseState = Reusable.Reuse
      val idleTimeAllowedInPool = 30.seconds
      val maxLifetime: Duration = Duration.Inf
      val durationBetweenEvictionRuns = 5.seconds
      def maxPerKey[K](k: K): Int = Function.const(100)(k)
      val maxIdle = 100
      val maxTotal = 100
      val fairness = Fairness.Fifo
      def onReaperException[F[_]: Applicative] = { (t: Throwable) =>
        Function.const(Applicative[F].unit)(t)
      }
      def metricsProvider[F[_]: Applicative]: Metrics.Provider[F] = Metrics.Provider.noop
    }
  }
}
