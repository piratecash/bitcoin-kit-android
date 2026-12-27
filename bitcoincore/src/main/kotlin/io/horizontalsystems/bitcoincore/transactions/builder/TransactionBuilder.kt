package io.horizontalsystems.bitcoincore.transactions.builder

import io.horizontalsystems.bitcoincore.core.IPluginData
import io.horizontalsystems.bitcoincore.core.IRecipientSetter
import io.horizontalsystems.bitcoincore.models.FeeRate
import io.horizontalsystems.bitcoincore.models.TransactionDataSortType
import io.horizontalsystems.bitcoincore.storage.UnspentOutput
import io.horizontalsystems.bitcoincore.storage.UtxoFilters

class TransactionBuilder(
    private val recipientSetter: IRecipientSetter,
    private val outputSetter: OutputSetter,
    private val inputSetter: InputSetter,
    private val lockTimeSetter: LockTimeSetter,
    private val transactionVersion: Int
) {

    fun buildTransaction(
        toAddress: String,
        memo: String?,
        value: Long,
        feeRate: FeeRate,
        senderPay: Boolean,
        sortType: TransactionDataSortType,
        unspentOutputs: List<UnspentOutput>?,
        pluginData: Map<Byte, IPluginData>,
        rbfEnabled: Boolean,
        changeToFirstInput: Boolean,
        filters: UtxoFilters
    ): MutableTransaction {
        val mutableTransaction = MutableTransaction()
        mutableTransaction.transaction.version = transactionVersion

        recipientSetter.setRecipient(mutableTransaction, toAddress, value, pluginData, false, memo)
        inputSetter.setInputs(
            mutableTransaction,
            feeRate,
            senderPay,
            unspentOutputs,
            sortType,
            rbfEnabled,
            changeToFirstInput,
            filters,
        )
        lockTimeSetter.setLockTime(mutableTransaction)

        outputSetter.setOutputs(mutableTransaction, sortType)

        return mutableTransaction
    }

    fun buildTransaction(
        unspentOutput: UnspentOutput,
        toAddress: String,
        memo: String?,
        feeRate: FeeRate,
        sortType: TransactionDataSortType,
        rbfEnabled: Boolean
    ): MutableTransaction {
        val mutableTransaction = MutableTransaction(false)
        mutableTransaction.transaction.version = transactionVersion

        recipientSetter.setRecipient(
            mutableTransaction,
            toAddress,
            unspentOutput.output.value,
            mapOf(),
            false,
            memo
        )
        inputSetter.setInputs(mutableTransaction, unspentOutput, feeRate, rbfEnabled)
        lockTimeSetter.setLockTime(mutableTransaction)

        outputSetter.setOutputs(mutableTransaction, sortType)

        return mutableTransaction
    }

    open class BuilderException : Exception() {
        class FeeMoreThanValue : BuilderException()
        class NotSupportedScriptType : BuilderException()
    }
}
