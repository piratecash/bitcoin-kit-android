package io.horizontalsystems.bitcoincore.managers

import io.horizontalsystems.bitcoincore.DustCalculator
import io.horizontalsystems.bitcoincore.models.FeeRate
import io.horizontalsystems.bitcoincore.storage.UnspentOutput
import io.horizontalsystems.bitcoincore.storage.UtxoFilters
import io.horizontalsystems.bitcoincore.transactions.TransactionSizeCalculator
import io.horizontalsystems.bitcoincore.transactions.scripts.ScriptType

class UnspentOutputSelector(
    private val calculator: TransactionSizeCalculator,
    private val dustCalculator: DustCalculator,
    private val unspentOutputProvider: IUnspentOutputProvider,
    private val outputsLimit: Int? = null
) : IUnspentOutputSelector {

    fun getAll(filters: UtxoFilters): List<UnspentOutput> {
        return unspentOutputProvider.getSpendableUtxo(filters)
    }

    @Throws(SendValueErrors::class)
    override fun select(
        value: Long,
        memo: String?,
        feeRate: FeeRate,
        outputScriptType: ScriptType,
        changeType: ScriptType,
        senderPay: Boolean,
        pluginDataOutputSize: Int,
        changeToFirstInput: Boolean,
        filters: UtxoFilters
    ): SelectedUnspentOutputInfo {
        val sortedOutputs = unspentOutputProvider.getSpendableUtxo(filters)
            .sortedBy { it.output.value }

        // check if value is not dust. recipientValue may be less, but not more
        if (value < dustCalculator.dust(outputScriptType)) {
            throw SendValueErrors.Dust
        }

        val params = UnspentOutputQueue.Parameters(
            value = value,
            senderPay = senderPay,
            memo = memo,
            feeRate = feeRate,
            outputsLimit = outputsLimit,
            outputScriptType = outputScriptType,
            changeType = changeType,
            pluginDataOutputSize = pluginDataOutputSize,
            changeToFirstInput = changeToFirstInput,
        )
        val queue = UnspentOutputQueue(params, calculator, dustCalculator)

        // select unspentOutputs with the least value until we get the needed value
        var lastError: SendValueErrors? = null
        for (unspentOutput in sortedOutputs) {
            queue.push(unspentOutput)

            try {
                return queue.calculate()
            } catch (error: SendValueErrors) {
                lastError = error
            }
        }
        throw lastError ?: SendValueErrors.InsufficientUnspentOutputs
    }

}
