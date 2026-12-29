output "firestore_database_name" {
  description = "Firestore Native Mode database name."
  value       = google_firestore_database.default.name
}

output "push_trigger_service_account_email" {
  description = "Least-privilege service account email for the Firestore-to-FCM silent push trigger."
  value       = google_service_account.push_trigger.email
}

output "invite_app_links_base_url" {
  description = "Verified Android App Links base URL served by Firebase Hosting."
  value       = "https://${var.invite_host}/invite/"
}
