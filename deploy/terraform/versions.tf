terraform {
  required_version = ">= 1.11" # write-only arguments, which keep the password out of the state

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.75"
    }
    random = {
      source  = "hashicorp/random"
      version = "~> 3.9"
    }
  }
  # State stays on this machine. Configure a backend before more than one person uses this.
}

provider "aws" {
  region = var.region
  default_tags {
    tags = { Project = var.name }
  }
}
