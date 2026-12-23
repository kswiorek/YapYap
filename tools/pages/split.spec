# One package of the split desktop RPM (split-rpm.sh passes the macros). It holds files that are built already, so
# rpm neither changes them nor looks for what they need: jpackage's package names its dependencies itself.
Name: %{package}
Version: %{package_version}
Release: 1
Summary: %{package_summary}
License: Unknown
AutoReqProv: no
%include %{requires_file}

%global debug_package %{nil}
%global __os_install_post %{nil}
%global _build_id_links none
%global _binary_payload w19T0.zstdio

%description
%{package_summary}

%install
mkdir -p %{buildroot}
cp -a %{content_root}/. %{buildroot}

%files -f %{content_files}
%defattr(-,root,root,-)
