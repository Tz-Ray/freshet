variable "region" {
  type    = string
  default = "us-east-1"
}

variable "name" {
  description = "Prefix for everything that is created."
  type        = string
  default     = "freshet"
}

variable "image_tag" {
  description = "Tag of the image pushed to the repository this creates. Tags there cannot be overwritten."
  type        = string
}

variable "vpc_cidr" {
  type    = string
  default = "10.40.0.0/16"
}

variable "client_cidrs" {
  description = "Private networks, such as a VPN or a peered VPC, whose machines may use the API. There is no login, so keep this narrow. Empty means nobody."
  type        = set(string)
  default     = []

  validation {
    condition     = !contains(var.client_cidrs, "0.0.0.0/0")
    error_message = "The API has no authentication and must not be open to every address."
  }
}

variable "certificate_arn" {
  description = "ACM certificate for HTTPS on the internal load balancer. Without one it serves plain HTTP inside the VPC."
  type        = string
  default     = null
}

variable "workers" {
  description = "Worker tasks, one vCPU each, on Spot. Zero while idle costs nothing and loses nothing."
  type        = number
  default     = 4
}

variable "db_instance_class" {
  type    = string
  default = "db.t4g.micro"
}

variable "db_multi_az" {
  type    = bool
  default = false
}

variable "db_password_version" {
  description = "Raise by one to generate a new database password, then redeploy the services so that they read it."
  type        = number
  default     = 1
}

variable "endpoint_zones" {
  description = "Availability zones with their own VPC endpoints. With one, losing that zone stops new tasks from starting; running ones go on."
  type        = number
  default     = 1

  validation {
    condition     = var.endpoint_zones >= 1 && var.endpoint_zones <= 3
    error_message = "Choose 1 to 3."
  }
}

variable "protect_data" {
  description = "Refuse to delete the database, and take a snapshot when it goes. Set to false, and apply, before destroying."
  type        = bool
  default     = true
}

variable "log_retention_days" {
  type    = number
  default = 14
}
