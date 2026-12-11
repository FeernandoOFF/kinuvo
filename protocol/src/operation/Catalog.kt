package kinuvo.protocol.operation

/** Every operation a Server binds, by family. A plugin's operations join the runtime catalog as descriptors. */
object Catalog {
    val families: List<OperationFamily<*>> = emptyList()
    val operations: List<Operation<*, *>> get() = families.flatMap { it.operations }
    val descriptors: List<OperationDescriptor> get() = operations.map { it.descriptor }
}
