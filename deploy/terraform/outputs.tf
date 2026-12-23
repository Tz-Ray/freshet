output "api" {
  description = "Reachable from client_cidrs only."
  value       = "${lower(aws_lb_listener.api.protocol)}://${aws_lb.api.dns_name}"
}

output "repository" {
  description = "Push the image here."
  value       = aws_ecr_repository.this.repository_url
}
