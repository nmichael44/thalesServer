package app.entrypoints

object EntryPointUtils:
  def invalidResultType[F[_], T](epErrors: EntryPointErrors[F], entryPoint: String): F[T] =
    epErrors.internalServerError[T](s"$entryPoint: Invalid result type returned.")
  end invalidResultType
end EntryPointUtils
