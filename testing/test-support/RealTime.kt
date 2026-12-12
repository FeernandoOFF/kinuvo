package kinuvo.testing

/** Marks a test file, class or function that legitimately uses real time, threads or sockets. */
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS, AnnotationTarget.FILE)
@Retention(AnnotationRetention.SOURCE)
annotation class RealTime
