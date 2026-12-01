/**
 * Component-facing API types, derived from the generated Trainer Core contract types.
 * Regenerate with `pnpm gen:api` after editing contracts/openapi/trainer-core.yaml.
 */
import type { components } from './generated/trainer-core'

type Schemas = components['schemas']

export type ApiError = Schemas['Error']

export type MasteryTopic = Schemas['MasteryTopic']
export type Overview = Schemas['LearningReport']
export type Backlog = Schemas['SchedulerBacklog']

export type UpdateTrainingSettings = Schemas['UpdateTrainingSettings']
export type TrainingSettings = Schemas['TrainingSettings']

export type Session = Schemas['Session']
export type QuestionType = Schemas['QuestionType']
export type QuestionOption = Schemas['QuestionOption']
/** Safe presentation of a pending question: no answer, explanation or sources. */
export type Question = Schemas['SafeQuestion']
export type Assignment = Schemas['Assignment']
export type TopicContext = Schemas['TopicContext']
export type GenerationProfile = Schemas['GenerationProfile']
export type NextAssignment = Schemas['NextAssignment']

export type Explanation = Schemas['Explanation']
export type QuestionSource = Schemas['QuestionSource']
export type Attempt = Schemas['Attempt']
export type RejectedGeneratedQuestion = Schemas['RejectedGeneratedQuestion']

export type QuestionStatus = Schemas['QuestionStatus']
export type QuestionContent = Schemas['QuestionContent']
export type QuestionSummary = Schemas['QuestionSummary']
export type QuestionPage = Schemas['QuestionPage']
export type QuestionAttemptSummary = Schemas['QuestionAttemptSummary']
export type QuestionDetail = Schemas['QuestionDetail']
export type QuestionLifecycleResult = Schemas['QuestionLifecycleResult']

export type KnowledgeDomain = Schemas['KnowledgeDomain']
export type TopicTraining = Schemas['TopicTraining']
export type KnowledgeTopicNode = Schemas['KnowledgeTopicNode']
export type KnowledgeCatalogTree = Schemas['KnowledgeCatalogTree']
export type KnowledgeTopicSearchResult = Schemas['KnowledgeTopicSearchResult']
export type KnowledgeTopicSearchResponse = Schemas['KnowledgeTopicSearchResponse']
export type KnowledgeTopicDetail = Schemas['KnowledgeTopicDetail']
