terraform {
  required_version = ">= 1.7.0"

  required_providers {
    google = {
      source  = "hashicorp/google"
      version = ">= 6.0.0, < 7.0.0"
    }
    google-beta = {
      source  = "hashicorp/google-beta"
      version = ">= 6.0.0, < 7.0.0"
    }
  }
}

provider "google" {
  project = var.project_id
  region  = var.region
}

provider "google-beta" {
  project = var.project_id
  region  = var.region
}

locals {
  common_labels = {
    app         = "flashpaper"
    environment = var.environment
    managed_by  = "terraform"
  }

  # Zero-API-server native Firebase/GCP BaaS APIs:
  # Firestore, Storage, Firebase Auth, FCM, App Check, Hosting, Cloud Functions v2,
  # Google Weather API, and Google Maps SDK for Android.
  required_services = toset([
    "cloudbuild.googleapis.com",
    "cloudfunctions.googleapis.com",
    "drive.googleapis.com",
    "eventarc.googleapis.com",
    "fcm.googleapis.com",
    "firebase.googleapis.com",
    "firebaseappcheck.googleapis.com",
    "firebasehosting.googleapis.com",
    "firebasestorage.googleapis.com",
    "firestore.googleapis.com",
    "identitytoolkit.googleapis.com",
    "maps-android-backend.googleapis.com",
    "run.googleapis.com",
    "storage.googleapis.com",
    "weather.googleapis.com",
  ])
}

# -----------------------------------------------------------------------------
# Enable Native GCP & Firebase BaaS APIs
# -----------------------------------------------------------------------------

resource "google_project_service" "enabled" {
  for_each           = local.required_services
  project            = var.project_id
  service            = each.value
  disable_on_destroy = false
}

# -----------------------------------------------------------------------------
# Firestore Native Mode Database (Replaces CloudKit Private/Shared/Public DBs)
# -----------------------------------------------------------------------------

resource "google_firestore_database" "default" {
  project                           = var.project_id
  name                              = "(default)"
  location_id                       = var.firestore_location
  type                              = "FIRESTORE_NATIVE"
  concurrency_mode                  = "PESSIMISTIC"
  app_engine_integration_mode       = "DISABLED"
  point_in_time_recovery_enablement = var.environment == "prod" ? "POINT_IN_TIME_RECOVERY_ENABLED" : "POINT_IN_TIME_RECOVERY_DISABLED"
  delete_protection_state           = var.firestore_delete_protection ? "DELETE_PROTECTION_ENABLED" : "DELETE_PROTECTION_DISABLED"

  depends_on = [google_project_service.enabled]
}

resource "google_firestore_field" "push_routes_expiry" {
  project    = var.project_id
  database   = google_firestore_database.default.name
  collection = "pushRoutes"
  field      = "expiresAt"
  # Matches firestore.indexes.json: TTL cleanup with no single-field indexes on the expiry timestamp.
  index_config {}
  ttl_config {}
}

resource "google_firestore_field" "push_limits_expiry" {
  project    = var.project_id
  database   = google_firestore_database.default.name
  collection = "pushLimits"
  field      = "expiresAt"
  # Matches firestore.indexes.json: TTL cleanup with no single-field indexes on the expiry timestamp.
  index_config {}
  ttl_config {}
}

resource "google_firestore_field" "push_route_limits_expiry" {
  project    = var.project_id
  database   = google_firestore_database.default.name
  collection = "pushRouteLimits"
  field      = "expiresAt"
  # Matches firestore.indexes.json: TTL cleanup with no single-field indexes on the expiry timestamp.
  index_config {}
  ttl_config {}
}

resource "google_firestore_field" "peer_rooms_expiry" {
  project    = var.project_id
  database   = google_firestore_database.default.name
  collection = "peerRooms"
  field      = "expiresAt"
  # Matches firestore.indexes.json: TTL cleanup with no single-field indexes on the expiry timestamp.
  index_config {}
  ttl_config {}
}

resource "google_firestore_field" "peer_room_invites_expiry" {
  project    = var.project_id
  database   = google_firestore_database.default.name
  collection = "peerRoomInvites"
  field      = "expiresAt"
  # Matches firestore.indexes.json: TTL cleanup with no single-field indexes on the expiry timestamp.
  index_config {}
  ttl_config {}
}

resource "google_firestore_field" "video_envelopes_expiry" {
  project    = var.project_id
  database   = google_firestore_database.default.name
  collection = "videoEnvelopes"
  field      = "expiresAt"
  # Matches firestore.indexes.json: TTL cleanup for undelivered VideoEnvelopes when a recipient departs.
  index_config {}
  ttl_config {}
}

# -----------------------------------------------------------------------------
# Least-Privilege IAM for Managed Firestore-to-FCM Push Trigger (Functions v2)
# -----------------------------------------------------------------------------

# The public preview renderer reads bundled artwork only. It needs no project roles.
resource "google_service_account" "invite_preview" {
  project      = var.project_id
  account_id   = "flashpaper-${var.environment}-invites"
  display_name = "Flashpaper Invite Previews (${var.environment})"
  description  = "Public invitation metadata and card rendering. No project roles."

  depends_on = [google_project_service.enabled]
}

resource "google_service_account" "push_trigger" {
  project      = var.project_id
  account_id   = "flashpaper-${var.environment}-push"
  display_name = "Flashpaper Push Trigger (${var.environment})"
  description  = "Least-privilege runtime identity for the Firestore-to-FCM silent push Cloud Function v2"

  depends_on = [google_project_service.enabled]
}

# Read recipient FCM device tokens & group membership and prune UNREGISTERED tokens.
resource "google_project_iam_member" "push_trigger_firestore_user" {
  project = var.project_id
  role    = "roles/datastore.user"
  member  = "serviceAccount:${google_service_account.push_trigger.email}"
}

# Dispatch strictly data-only silent FCM wakeup pushes.
resource "google_project_iam_member" "push_trigger_fcm_admin" {
  project = var.project_id
  role    = "roles/firebasecloudmessaging.admin"
  member  = "serviceAccount:${google_service_account.push_trigger.email}"
}

# Receive managed Cloud Functions v2 Firestore document creation events.
resource "google_project_iam_member" "push_trigger_eventarc_receiver" {
  project = var.project_id
  role    = "roles/eventarc.eventReceiver"
  member  = "serviceAccount:${google_service_account.push_trigger.email}"
}

# The receipt and group-deletion triggers remove legacy ciphertext from the default Firebase bucket.
resource "google_storage_bucket_iam_member" "push_trigger_legacy_cleanup" {
  bucket = var.firebase_storage_bucket != "" ? var.firebase_storage_bucket : "${var.project_id}.firebasestorage.app"
  role   = "roles/storage.objectUser"
  member = "serviceAccount:${google_service_account.push_trigger.email}"
}
