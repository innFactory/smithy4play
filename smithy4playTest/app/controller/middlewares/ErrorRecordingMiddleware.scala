package controller.middlewares

import de.innfactory.smithy4play.middleware.MiddlewareBase
import de.innfactory.smithy4play.{ RouteResult, RoutingContext }
import smithy4s.Blob
import smithy4s.http.HttpResponse

import java.util.concurrent.atomic.AtomicReference
import javax.inject.{ Inject, Singleton }
import scala.concurrent.ExecutionContext

@Singleton
class ErrorRecordingMiddleware @Inject() (implicit executionContext: ExecutionContext) extends MiddlewareBase {

  val lastError: AtomicReference[Option[(String, Int)]] = new AtomicReference(None)

  override protected def logic(
    r: RoutingContext,
    next: RoutingContext => RouteResult[HttpResponse[Blob]]
  ): RouteResult[HttpResponse[Blob]] =
    next(r).leftMap { e =>
      lastError.set(Some((r.requestHeader.path, e.status.statusCode)))
      e
    }

}
