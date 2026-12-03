// Executable selectors are reviewed code. Registry prose and mapping text never become commands.
const parameterized = (method, type, values) => ({ method, type, values })
const java = (className, entries) => {
  const methods = entries.map((entry) => typeof entry === 'string' ? entry : entry.method)
  const invocations = entries.flatMap((entry) => typeof entry === 'string'
    ? [{ method: entry, raw_name: entry, arguments: null }]
    : entry.values.map((value, index) => ({
      method: entry.method, raw_name: `${entry.method}(${entry.type})[${index + 1}]`,
      arguments: Object.freeze(entry.type === '' ? { repetition: index + 1 } : { value }),
    })))
  return Object.freeze({
    class_name: className, test_file: `server/src/test/java/${className.replaceAll('.', '/')}.java`,
    methods: Object.freeze(methods), invocations: Object.freeze(invocations.map(Object.freeze)),
  })
}
const recipe = (id, tests, { unit = false, http = true, rabbit = false, storage = false,
  worker = 'in_process_services', unitCases = [] } = {}) => Object.freeze({
  id, mapping_file: 'evals/non-auth-mappings.v3.json', source_scope: 'server', source_files: Object.freeze([]),
  tests: Object.freeze(tests), resources: Object.freeze({ mysql: !unit, rabbit, storage }),
  evidence: Object.freeze({
    level: unit ? 'unit' : 'integration', database: unit ? 'none' : 'real',
    http: !unit && http ? 'real' : 'none', browser: 'none',
    broker: rabbit ? 'real-rabbitmq' : 'none', storage: storage ? 'real-s3' : 'none',
    worker: unit ? 'none' : worker, unit_assertions: Object.freeze(unitCases),
  }),
})

export const NON_AUTH_RECIPES = Object.freeze([
  recipe('planning-rules-unit', [
    java('dev.offerflow.calendar.CalendarServiceTest', [
      'checksOverlapOnlyAfterAcquiringTheOwnerLockAndDoesNotPublishOnConflict',
      parameterized('everyOverlappingShapeRejectsWithoutChangingTheCalendar', 'String', ['partial', 'containing', 'contained', 'identical']),
    ]),
    java('dev.offerflow.plans.PlanProposalServiceTest', [
      'conf003EmptyCalendarProducesAnExplainedUnscheduledDraftRatherThanAllDayAvailability',
      parameterized('conf006InvalidDurationsProduceNoCandidateAndExplainTheRejectedCondition', 'int', [-1, 0, 241]),
      'conf006ShortWindowsAndDeadlinesDoNotProduceUnexecutableArrangements',
    ]),
  ], { unit: true }),
  recipe('calendar-http-integration', [
    java('dev.offerflow.BusinessApiIT', [
      'crossZoneCalendarAndListProjectionsPreserveInstantsAndPureDates',
      parameterized('concurrentOverlappingBookingsHaveExactlyOneWinnerAndOneCommittedRevision', '', Array.from({ length: 8 }, (_, index) => index + 1)),
      'concurrentIdenticalCalendarRequestsReplayTheWinnerEvenAfterCancellation',
    ]),
  ]),
  recipe('plans-http-integration', [
    java('dev.offerflow.agents.PlanCoreIT', [
      'draftsEditsRejectionAndForgedApprovalNeverWriteFormalResourcesAndEveryRouteIsProtected',
      parameterized('eachConfirmationBindingIsRejectedIndependentlyOverProtectedHttp', 'String',
        ['owner', 'revision', 'input-id', 'input-hash', 'source', 'calendar', 'digest', 'expiry', 'consumed']),
      parameterized('actualEditsAndTombstonesMakeOldServerConfirmationsUnusable', 'String', ['plan', 'evidence', 'materials', 'calendar', 'deleted']),
      'completedReplayIgnoresLaterCalendarVersionsButDifferentContentAndDifferentOwnersCannotReuseIt',
      parameterized('realMysqlFailureRollsBackResourcesConsumptionAndRevisionThenSameKeyRetryCreatesOnlyOneGroup', 'String', ['reminder', 'final-result']),
    ]),
    java('dev.offerflow.agents.PlanConcurrencyIT', [
      parameterized('manualCalendarMoveAndConfirmationSerializeWithoutRebasing', 'boolean', [false, true]),
      'twoIndependentKeysConsumeTheSameConfirmationOnlyOnce',
      parameterized('processingReplayReturnsPromptlyEvenWhenAnExpiredExecutorStillOwnsItsRow', 'boolean', [false, true]),
    ]),
    java('dev.offerflow.agents.AgentCoreIT', ['modelSuppliedApprovalNeverCreatesFormalResources']),
  ]),
  recipe('jobs-database-integration', [
    java('dev.offerflow.jobs.JobsCoreIT', ['creationOutboxAndIdempotencyRollBackTogetherAndRetryKeepsOneIdentity']),
    java('dev.offerflow.reminders.ReminderCoreIT', [
      'aCompletedResultIsDiscardedAfterRescheduleOrRoundCancellation',
      'materializingBeforeDisablePreservesTheUnreadNoticeAndDoesNotPretendToWithdrawIt',
    ]),
  ], { http: false }),
  recipe('jobs-rabbit-integration', [
    java('dev.offerflow.jobs.RabbitBrokerIT', [
      'realBrokerOutageExhaustionNeedsExplicitRecoveryAndPreservesTheEvent',
      'aLostConfirmationReplaysTheSameEventAfterRealBrokerAcceptance',
      'twoRealDeliveriesCannotBothClaimTheSamePersistentStage',
      'closingTheConnectionAtAckRedeliversAnAlreadyCommittedResultWithoutExecutingAgain',
      'processDeathAfterClaimRecoversFromDatabaseWithANewLeaseAndFiniteAttempt',
      'aLateWorkerCannotOverwriteTheResultOfAReplacementDeliveredThroughRabbitMQ',
      'brokerAndWorkerRestartPreserveTheCommittedCheckpointAndResumeOnlyTheUnfinishedStage',
    ]),
    java('dev.offerflow.BusinessApiIT', ['persistedCheckpointAndRetryStatesAreExposedWithoutPretendingTheJobCompleted']),
  ], { rabbit: true, worker: 'separate_probe_jvm' }),
  recipe('parsing-ledger-integration', [
    java('dev.offerflow.parsing.ParsingCoreIT', [
      'globalBudgetAtomicallyAdmitsOnlyOneOfTwoCompetingOwners',
      'ownerDailyBudgetCannotBeBypassedByStartingAnotherAssetOrRequest',
      'uncertainInterruptedInvocationRetainsItsReservationAndAllowsOnlyMatchingLateSettlement',
      'timeoutUnknownUsageAndTheSixCallCapSurviveExplicitRetryAndIdempotentReplay',
      'cancellationDoesNotEraseUsageOrLetAnInFlightSuccessReopenTheJob',
      'knownUninvokedReservationReleasesOnlyItsOwnHoldAndRepeatedReceiptIsIdempotent',
      'unavailableBudgetStorageFailsClosedBeforeProviderWhileOrdinaryHttpStillWorks',
    ]),
  ]),
  recipe('agent-contract-integration', [
    java('dev.offerflow.agents.AgentCoreIT', [
      'repairSharesTheExactEightRequestLimitAndInvalidResponsesNeverBecomeEmptySuccess',
      'independentModelAndToolLoopsStopAtTheirExactDurableCaps',
      'waitingReleasesTheWorkerAndNewExplicitInputKeepsOriginalUsageAndImmutableHistory',
      'waitingScopeCanOnlyBeNarrowedByExplicitResumeWithANewImmutableInput',
      parameterized('missingRequiredInputsNeverBecomeASuccessfulReducedScopeReview', 'String',
        ['case-materials', 'unrecognized-required-evidence']),
      'partialUnknownAndMissingOptionalEvidenceStayVisibleAndCannotBeHiddenByTheModel',
      'activeTimeReservationAndRestartDoNotResetTheOneHundredEightySecondLimit',
      'historicalReviewAndActionContentsStayUnchangedWhenEvidenceIsManuallyRevised',
    ]),
    java('dev.offerflow.agents.PlanPoolIT', [
      parameterized('humanReviewWaitingUsesNoExecutionResourcesAndNeitherResetsNorSpendsAgentAllowance', 'String', ['confirm', 'reject', 'expire']),
    ]),
  ], { unitCases: ['BUD-007', 'BUD-008'] }),
  recipe('agent-worker-integration', [
    java('dev.offerflow.agents.AgentDeliveryIT', ['fullSlotsRecoverFromProvenProcessExitAndRestartReusesCheckpointsWithoutResettingUnknownFees']),
  ], { rabbit: true, worker: 'separate_production_jvm' }),
  recipe('physical-upload-integration', [
    java('dev.offerflow.assets.AssetStorageIT', [
      'everySupportedFormatIsActuallyDecodedByTheProductionWorker',
      'everyFormatEnforcesItsExactByteLimitOverRealHttp',
      'realAudioDurationBoundaryDoesNotTrustClientDuration',
      'compressedImagePixelLimitAndDeclaredMimeMismatchAreRejected',
      'badTypeDamagedMediaOversizedDimensionsAndEncryptedPdfAreNotReady',
      'killedWorkerRestartsFromTheDurableLeaseWithIsolatedInspectorLimits',
      'inspectorTimeoutRecordsFailureCleansTemporaryBytesAndUnblocksOtherWork',
      'serverVerificationRejectsMissingAndChangedUploadedObjects',
      'filenamesCannotChooseObjectKeysTemporaryPathsOrInspectorCommands',
    ]),
    java('dev.offerflow.assets.ParsingDeliveryIT', ['everyExistingKindUsesRealVerifiedMetadataAndExplicitlySyntheticDurableText']),
  ], { rabbit: true, storage: true, worker: 'separate_production_jvm' }),
  recipe('physical-deletion-integration', [
    java('dev.offerflow.assets.AssetStorageIT', [
      'authenticatedUploadQueueVerificationOriginalAndDeletionUseRealBytes',
      'realStorageFailureExhaustsThePersistentBudgetAndExplicitRecoveryRetainsHistory',
      'aLateConditionalUploadCannotReplaceThePermanentEmptyDeletionBarrier',
      'cleanupIgnoresForgedLeaseTargetsAndCannotEraseAnotherOwnersOriginal',
    ]),
    java('dev.offerflow.assets.ParsingDeliveryIT', [
      'deletionInvalidatesQueuedParsingAndARealLateMessageCannotReopenTheResult',
      'completedEvidenceIsPurgedAfterRealCleanupLateRedeliveryAndWorkerRestart',
      'realOriginalCleanupPurgesCompletedAndUnknownReviewsAcrossRestartAndBrokerRedelivery',
    ]),
    java('dev.offerflow.agents.AgentCoreIT', ['tombstonesBlockCapturedToolAndSearchInputsBeforePhysicalPurge']),
  ], { rabbit: true, storage: true, worker: 'separate_production_jvm' }),
  recipe('deletion-publication-integration', [
    java('dev.offerflow.assets.ParsingDeliveryIT', [
      'deletionInvalidatesQueuedParsingAndARealLateMessageCannotReopenTheResult',
      'realOriginalCleanupPurgesCompletedAndUnknownReviewsAcrossRestartAndBrokerRedelivery',
    ]),
    java('dev.offerflow.agents.AgentCoreIT', [
      parameterized('publicationRejectionCommitsAnExpiredTerminalStateInsteadOfRollingBack', 'String',
        ['deleted', 'invalidated', 'verification-invalidated', 'malformed-proposal']),
    ]),
  ], { rabbit: true, storage: true, worker: 'separate_production_jvm' }),
])

export function expectedInvocations(test) {
  return test.invocations ?? test.methods.map((method) => ({ method, raw_name: method, arguments: null }))
}

export function bindInvocations(test, observed) {
  const expected = expectedInvocations(test)
  if (observed.length !== expected.length
      || new Set(observed.map((item) => item.name)).size !== observed.length
      || expected.some((item) => !observed.some((entry) => entry.name === item.raw_name))) {
    throw new Error('recipe selectors are missing or unexpected; exact parameter/repetition instances must be unique')
  }
  return observed.map((entry) => {
    const binding = expected.find((item) => item.raw_name === entry.name)
    return { ...entry, name: binding.method, raw_name: entry.name, arguments: binding.arguments }
  })
}
