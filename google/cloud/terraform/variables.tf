variable "project_id" {
  description = "Google Cloud / Firebase project ID for Flashpaper native BaaS resources."
  type        = string
}

variable "region" {
  description = "Primary GCP region for Cloud Storage buckets and Cloud Functions v2."
  type        = string
  default     = "us-central1"
}

variable "firestore_location" {
  description = "Firestore Native Mode database location (e.g. nam5, eur3, us-central1)."
  type        = string
  default     = "nam5"
}

variable "environment" {
  description = "Deployment environment identifier (dev, staging, prod)."
  type        = string
  default     = "prod"

  validation {
    condition     = contains(["dev", "staging", "prod"], var.environment)
    error_message = "environment must be one of: dev, staging, prod."
  }
}

variable "app_package_name" {
  description = "Android application ID used for App Links and Play Integrity App Check."
  type        = string
  default     = "com.joeblau.flashpaper"
}

variable "invite_host" {
  description = "Verified Android App Links domain for Flashpaper group invitations."
  type        = string
  default     = "flashpaper.joeblau.com"
}

variable "orphaned_envelope_retention_days" {
  description = "Safety-net GCS lifecycle age (days) for orphaned encrypted .dat message blobs under groups/."
  type        = number
  default     = 365

  validation {
    condition     = var.orphaned_envelope_retention_days >= 30
    error_message = "orphaned_envelope_retention_days must be at least 30 days to protect pending deliveries."
  }
}

variable "firestore_delete_protection" {
  description = "Enable deletion protection on the default Firestore Native database."
  type        = bool
  default     = true
}

variable "firebase_storage_bucket" {
  description = "Default Firebase Storage bucket whose legacy objects the cleanup triggers delete. Defaults to <project_id>.firebasestorage.app."
  type        = string
  default     = ""
}
