data "aws_caller_identity" "current" {}

locals {
  home_oidc_issuer = "oidc.home.ruchij.com"
}
