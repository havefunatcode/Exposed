package org.jetbrains.exposed.v1.core.transactions.suspend

import kotlinx.coroutines.ThreadContextElement
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.exposedLogger
import org.jetbrains.exposed.v1.core.transactions.TransactionsHolderProvider
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * A coroutine context element that manages thread-local transaction state for coroutines.
 *
 * This element ensures that when a coroutine is suspended and resumed on a different thread,
 * the transaction is properly restored to the thread-local stack.
 *
 * @property transaction The transaction to be managed in the coroutine context.
 * @suppress
 */
@InternalApi
class TransactionContextElement(
    private val transaction: Transaction
) : ThreadContextElement<List<Transaction>?>, AbstractCoroutineContextElement(TransactionContextElement) {

    companion object Key : CoroutineContext.Key<TransactionContextElement>

    /**
     * Returns every transaction registered in this coroutine context, outermost first, including this
     * element's [transaction]. Each enclosing suspend transaction is registered in the coroutine context
     * under its own transaction manager's key, so the context holds the whole chain of enclosing
     * transactions even though their [TransactionContextElement]s share one [Key].
     */
    private fun CoroutineContext.registeredTransactions(): List<Transaction> {
        val chain = mutableListOf<Transaction>()
        fold(chain) { acc, element ->
            (element as? TransactionContextHolder)?.transaction?.let { acc.add(it) }
            acc
        }
        // The element's own transaction is always registered with it; kept as a safeguard
        if (chain.none { it.transactionId == transaction.transactionId }) chain.add(transaction)
        return chain
    }

    /**
     * Returns whether [candidate] already holds its required position on the stack and needs no storing:
     * an enclosing transaction is required anywhere on the stack, while this element's own transaction
     * is required on top, because statements resolve the current transaction from the top of the stack.
     */
    private fun alreadyInPlace(candidate: Transaction, storedIds: List<String>): Boolean {
        if (candidate.transactionId == transaction.transactionId) {
            return TransactionsHolderProvider.holder.getTransactionOrNull()?.transactionId == candidate.transactionId
        }
        return candidate.transactionId in storedIds
    }

    /**
     * Updates the thread context when the coroutine is resumed on a thread.
     *
     * A suspension unwinds the thread-local stack of every enclosing suspend transaction, but on resume
     * the coroutine machinery restores only the elements still present in the context, and nested suspend
     * transactions keep a single [TransactionContextElement] there. This element therefore stores every
     * enclosing transaction registered in the coroutine context that the stack is missing, so code running
     * after a suspension still resolves the correct outer transactions. See EXPOSED-1166.
     *
     * The element's own transaction is stored even when it is already deeper in the stack (a nested
     * suspend transaction joins it), because statements resolve the current transaction from the top of
     * the stack; it is skipped only when it is already on top.
     *
     * @param context The coroutine context.
     * @return The transactions stored onto the stack, or null if none was missing.
     */
    override fun updateThreadContext(context: CoroutineContext): List<Transaction>? {
        val storedIds = TransactionsHolderProvider.holder.getTransactionsAsIds()
        val pushed = mutableListOf<Transaction>()
        for (candidate in context.registeredTransactions()) {
            if (alreadyInPlace(candidate, storedIds)) continue
            TransactionsHolderProvider.holder.storeTransaction(candidate)
            pushed.add(candidate)
        }
        return if (pushed.isEmpty()) null else pushed
    }

    /**
     * Restores the thread context when the coroutine is suspended or completed.
     * Pops every transaction that [updateThreadContext] stored, validating the top of the stack
     * before each pop.
     *
     * @param context The coroutine context.
     * @param oldState The transactions that were stored onto the stack by [updateThreadContext].
     */
    override fun restoreThreadContext(context: CoroutineContext, oldState: List<Transaction>?) {
        if (oldState == null) return

        for (stored in oldState.asReversed()) {
            // Check if stack is empty - this can happen if withThreadLocalTransaction already popped it
            val currentTransaction = TransactionsHolderProvider.holder.getTransactionOrNull()
            if (currentTransaction == null) {
                exposedLogger.warn(
                    "restoreThreadContext called for transaction ${stored.transactionId} but stack is already empty. " +
                        "This is likely because withThreadLocalTransaction already popped the transaction. Skipping restore."
                )
                return
            }

            // Check if the top of the stack is actually our transaction before popping
            if (currentTransaction.transactionId != stored.transactionId) {
                exposedLogger.warn(
                    "restoreThreadContext called for transaction ${stored.transactionId} but top of stack is ${currentTransaction.transactionId}. " +
                        "Skipping restore to avoid corrupting the stack."
                )
                return
            }

            TransactionsHolderProvider.holder.removeTransaction()
        }
    }
}
