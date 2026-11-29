/**
 * PXD-268 native lifecycle wire values. These types describe the versioned
 * HTTP contract; they do not grant runtime admission or consumer authority.
 */

export type MediaLifecycleAlias = `r1_${string}`;

export type MediaLifecycleEventType =
  | "media.upload.started"
  | "media.artifact.completed"
  | "media.job.accepted"
  | "media.job.cancelled"
  | "media.job.cancel_requested"
  | "media.stream.opened"
  | "media.stream.closed"
  | "media.job.completed"
  | "media.job.failed";

export type MediaLifecycleClassification = "PUBLIC" | "INTERNAL" | "CONFIDENTIAL" | "RESTRICTED";

interface MediaPublicLifecycleEventBase {
  readonly schemaVersion: "1.0.0";
  readonly eventRef: MediaLifecycleAlias;
  readonly tenantRef: MediaLifecycleAlias;
  readonly principalRef: MediaLifecycleAlias;
  readonly correlationRef: MediaLifecycleAlias;
  readonly causationRef: MediaLifecycleAlias | "";
  readonly aggregateRef: MediaLifecycleAlias;
  readonly aggregateVersion: number;
  readonly classification: MediaLifecycleClassification;
  readonly occurredAt: string;
  readonly appendFinality: "NON_FINAL_APPEND";
}

type MediaPublicLifecycleEventByType = {
  "media.upload.started": MediaPublicLifecycleEventBase & {
    readonly eventType: "media.upload.started";
    readonly aggregateType: "upload";
    readonly terminalReadbackRequired: false;
  };
  "media.artifact.completed": MediaPublicLifecycleEventBase & {
    readonly eventType: "media.artifact.completed";
    readonly aggregateType: "artifact";
    readonly terminalReadbackRequired: false;
  };
  "media.job.accepted": MediaPublicLifecycleEventBase & {
    readonly eventType: "media.job.accepted";
    readonly aggregateType: "job";
    readonly terminalReadbackRequired: false;
  };
  "media.job.cancelled": MediaPublicLifecycleEventBase & {
    readonly eventType: "media.job.cancelled";
    readonly aggregateType: "job";
    readonly terminalReadbackRequired: true;
  };
  "media.job.cancel_requested": MediaPublicLifecycleEventBase & {
    readonly eventType: "media.job.cancel_requested";
    readonly aggregateType: "job";
    readonly terminalReadbackRequired: false;
  };
  "media.stream.opened": MediaPublicLifecycleEventBase & {
    readonly eventType: "media.stream.opened";
    readonly aggregateType: "stream";
    readonly terminalReadbackRequired: false;
  };
  "media.stream.closed": MediaPublicLifecycleEventBase & {
    readonly eventType: "media.stream.closed";
    readonly aggregateType: "stream";
    readonly terminalReadbackRequired: false;
  };
  "media.job.completed": MediaPublicLifecycleEventBase & {
    readonly eventType: "media.job.completed";
    readonly aggregateType: "job";
    readonly terminalReadbackRequired: true;
  };
  "media.job.failed": MediaPublicLifecycleEventBase & {
    readonly eventType: "media.job.failed";
    readonly aggregateType: "job";
    readonly terminalReadbackRequired: true;
  };
};

export type MediaPublicLifecycleEvent = MediaPublicLifecycleEventByType[MediaLifecycleEventType];

export type MediaTranscodeResultPublic =
  | {
      readonly operationRef: "media.deliver.transcode";
      readonly artifactType: "DELIVERY_PACKAGE";
      readonly result: { readonly kind: "DELIVERY_PACKAGE"; readonly artifactVersionRef: MediaLifecycleAlias };
    }
  | {
      readonly operationRef: "media.deliver.transcode";
      readonly artifactType: "EXPLICIT_DELIVERY_OUTCOME";
      readonly result: {
        readonly kind: "EXPLICIT_DELIVERY_OUTCOME";
        readonly reference: MediaLifecycleAlias;
        readonly disposition: "NO_RECONSTRUCTION_OR_INFERENCE";
      };
    };

export type MediaTranscodeResult =
  | {
      readonly operationRef: "media.deliver.transcode";
      readonly artifactType: "DELIVERY_PACKAGE";
      readonly result: { readonly kind: "DELIVERY_PACKAGE"; readonly artifactVersionRef: string };
    }
  | {
      readonly operationRef: "media.deliver.transcode";
      readonly artifactType: "EXPLICIT_DELIVERY_OUTCOME";
      readonly result: {
        readonly kind: "EXPLICIT_DELIVERY_OUTCOME";
        readonly reference: string;
        readonly disposition: "NO_RECONSTRUCTION_OR_INFERENCE";
      };
    };

export interface MediaUploadStartedData {
  readonly uploadId: MediaLifecycleAlias;
  readonly expectedByteLength: number;
  readonly declaredMediaType?: string;
}

export interface MediaArtifactCompletedData {
  readonly artifactId: MediaLifecycleAlias;
  readonly artifactVersionId: MediaLifecycleAlias;
  readonly byteLength: number;
}

export interface MediaJobAcceptedData {
  readonly jobId: MediaLifecycleAlias;
  readonly operationRef: "media.operation-slice.submit-job";
  readonly admissionState: "ACCEPTED";
}

export interface MediaJobCancelledData {
  readonly jobId: MediaLifecycleAlias;
  readonly attemptId?: MediaLifecycleAlias;
  readonly cancellationDisposition: "CONFIRMED_CANCELLED";
}

export interface MediaJobCancelRequestedData {
  readonly jobId: MediaLifecycleAlias;
  readonly cancellationRequestId: MediaLifecycleAlias;
  readonly cancellationDisposition: "REQUESTED_NOT_FINAL";
}

export interface MediaStreamOpenedData {
  readonly streamSessionId: MediaLifecycleAlias;
  readonly streamKind: "AUDIO" | "VIDEO" | "MULTIMODAL";
  readonly streamState: "OPEN";
}

export interface MediaStreamClosedData {
  readonly streamSessionId: MediaLifecycleAlias;
  readonly lastAcceptedSequence: number;
  readonly streamState: "CLOSED";
}

export interface MediaJobCompletedData {
  readonly jobId: MediaLifecycleAlias;
  readonly attemptId: MediaLifecycleAlias;
  readonly jobState: "COMPLETED";
  readonly outputVersionRefs: readonly MediaLifecycleAlias[];
  readonly transcodeResult?: MediaTranscodeResultPublic;
}

export interface MediaJobFailedData {
  readonly jobId: MediaLifecycleAlias;
  readonly attemptId?: MediaLifecycleAlias;
  readonly jobState: "FAILED";
  readonly failureCode: string;
}

export interface MediaLifecycleEventDataByType {
  readonly "media.upload.started": MediaUploadStartedData;
  readonly "media.artifact.completed": MediaArtifactCompletedData;
  readonly "media.job.accepted": MediaJobAcceptedData;
  readonly "media.job.cancelled": MediaJobCancelledData;
  readonly "media.job.cancel_requested": MediaJobCancelRequestedData;
  readonly "media.stream.opened": MediaStreamOpenedData;
  readonly "media.stream.closed": MediaStreamClosedData;
  readonly "media.job.completed": MediaJobCompletedData;
  readonly "media.job.failed": MediaJobFailedData;
}

export type MediaNativeLifecycleFeedRecord = {
  [EventType in MediaLifecycleEventType]: {
    readonly recordVersion: 1;
    readonly event: MediaPublicLifecycleEventByType[EventType];
    readonly data: MediaLifecycleEventDataByType[EventType];
  };
}[MediaLifecycleEventType];

export interface MediaLifecycleEventPage {
  readonly authorityRef: string;
  readonly records: readonly MediaNativeLifecycleFeedRecord[];
  readonly checkpointVersion: number;
  readonly nextCursor?: string;
  readonly deliveryReceipt?: string;
}

export interface MediaLifecycleCheckpoint {
  readonly authorityRef: string;
  readonly consumerGroup: "media.lifecycle.v1";
  readonly version: number;
  readonly nativePosition: number;
  readonly cursor?: string;
}

export interface LifecycleCheckpointAck {
  readonly expectedVersion: number;
  readonly deliveryReceipt: string;
}

export interface MediaLifecycleJobReadback {
  readonly authorityRef: string;
  readonly aggregateRef: MediaLifecycleAlias;
  readonly jobState: "COMPLETED" | "FAILED" | "CANCELLED";
  readonly aggregateVersion: number;
  readonly terminal: true;
  readonly transcodeResult?: MediaTranscodeResult;
}
