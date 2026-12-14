output "firestore_database_name" {
  description = "Firestore Native Mode database name."
  value       = google_firestore_database.default.name
}

output "avatars_bucket_name" {
  description = "Cloud Storage bucket storing user and group avatars."
  value       = google_storage_bucket.avatars.name
}

output "envelopes_bucket_name" {
  description = "Cloud Storage bucket storing end-to-end encrypted message and VideoEnvelope ciphertexts."
  value       = google_storage_bucket.envelopes.name
}

output "push_trigger_service_account_email" {
  description = "Least-privilege service account email for the Firestore-to-FCM silent push trigger."
  value       = google_service_account.push_trigger.email
}

output "invite_app_links_base_url" {
  description = "Verified Android App Links base URL served by Firebase Hosting."
  value       = "https://${var.invite_host}/invite/"
}
