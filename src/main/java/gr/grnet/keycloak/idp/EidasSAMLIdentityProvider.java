/*
 * Copyright 2016 Red Hat, Inc. and/or its affiliates and other 
 * contributors as indicated by the @author tags.
 * 
 * eIDAS modifications, Copyright 2021 GRNET, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package gr.grnet.keycloak.idp;

import java.io.StringWriter;
import java.net.URI;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.stream.Collectors;

import javax.xml.crypto.dsig.CanonicalizationMethod;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.stream.XMLStreamWriter;

import org.keycloak.broker.provider.AuthenticationRequest;
import org.keycloak.broker.provider.IdentityBrokerException;
import org.keycloak.broker.provider.IdentityProviderDataMarshaller;
import org.keycloak.broker.provider.IdentityProviderMapper;
import org.keycloak.broker.saml.SAMLIdentityProvider;
import org.keycloak.broker.saml.SAMLIdentityProviderConfig;
import org.keycloak.common.util.PemUtils;
import org.keycloak.crypto.Algorithm;
import org.keycloak.crypto.KeyUse;
import org.keycloak.dom.saml.v2.metadata.AttributeConsumingServiceType;
import org.keycloak.dom.saml.v2.metadata.EntityDescriptorType;
import org.keycloak.dom.saml.v2.metadata.ExtensionsType;
import org.keycloak.dom.saml.v2.metadata.KeyDescriptorType;
import org.keycloak.dom.saml.v2.metadata.KeyTypes;
import org.keycloak.dom.saml.v2.metadata.LocalizedNameType;
import org.keycloak.dom.saml.v2.metadata.SPSSODescriptorType;
import org.keycloak.dom.saml.v2.protocol.AuthnRequestType;
import org.keycloak.events.EventBuilder;
import org.keycloak.models.AuthenticatorConfigModel;
import org.keycloak.models.IdentityProviderMapperModel;
import org.keycloak.models.KeyManager;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.protocol.LoginProtocol;
import org.keycloak.protocol.oidc.OIDCLoginProtocol;
import org.keycloak.protocol.saml.SAMLEncryptionAlgorithms;
import org.keycloak.protocol.saml.SamlProtocol;
import org.keycloak.protocol.saml.SamlService;
import org.keycloak.protocol.saml.SamlSessionUtils;
import org.keycloak.protocol.saml.mappers.SamlMetadataDescriptorUpdater;
import org.keycloak.protocol.saml.preprocessor.SamlAuthenticationPreprocessor;
import org.keycloak.saml.SAML2AuthnRequestBuilder;
import org.keycloak.saml.SAML2NameIDPolicyBuilder;
import org.keycloak.saml.SAML2RequestedAuthnContextBuilder;
import org.keycloak.saml.SPMetadataDescriptor;
import org.keycloak.saml.common.constants.JBossSAMLURIConstants;
import org.keycloak.saml.common.util.DocumentUtil;
import org.keycloak.saml.common.util.StaxUtil;
import org.keycloak.saml.common.util.StringUtil;
import org.keycloak.saml.processing.api.saml.v2.sig.SAML2Signature;
import org.keycloak.saml.processing.core.saml.v2.writers.SAMLMetadataWriter;
import org.keycloak.saml.processing.core.util.KeycloakKeySamlExtensionGenerator;
import org.keycloak.saml.validators.DestinationValidator;
import org.keycloak.util.JsonSerialization;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import gr.grnet.keycloak.idp.forms.CitizenCountrySelectorAuthenticator;
import gr.grnet.keycloak.idp.forms.CitizenCountrySelectorAuthenticatorFactory;
import gr.grnet.keycloak.idp.saml.EidasAuthnExtensionGenerator;
import gr.grnet.keycloak.idp.saml.EidasJaxrsSAML2BindingBuilder;
import gr.grnet.keycloak.idp.saml.EidasNodeCountryExtensionGenerator;
import gr.grnet.keycloak.idp.saml.EidasSAMLDataMarshaller;
import gr.grnet.keycloak.idp.saml.EidasSAMLEndpoint;
import gr.grnet.keycloak.idp.saml.EidasSAMLMetadataWriter;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.core.UriInfo;

public class EidasSAMLIdentityProvider extends SAMLIdentityProvider {

	private final EidasSAMLIdentityProviderConfig config;
	private final DestinationValidator destinationValidator;

	public EidasSAMLIdentityProvider(KeycloakSession session, EidasSAMLIdentityProviderConfig config,
			DestinationValidator destinationValidator) {
		super(session, config, destinationValidator);
		this.config = config;
		this.destinationValidator = destinationValidator;
	}

	@Override
	public EidasSAMLIdentityProviderConfig getConfig() {
		return this.config;
	}

	@Override
	public Object callback(RealmModel realm, AuthenticationCallback callback, EventBuilder event) {
		return new EidasSAMLEndpoint(session, this, getConfig(), callback, destinationValidator);
	}

	@Override
	public Response performLogin(AuthenticationRequest request) {
		try {
			UriInfo uriInfo = request.getUriInfo();
			RealmModel realm = request.getRealm();
			String issuerURL = getEntityId(uriInfo, realm);
			String destinationUrl = getConfig().getSingleSignOnServiceUrl();
			String nameIDPolicyFormat = getConfig().getNameIDPolicyFormat();

			if (nameIDPolicyFormat == null) {
				nameIDPolicyFormat = JBossSAMLURIConstants.NAMEID_FORMAT_PERSISTENT.get();
			}

			String protocolBinding = JBossSAMLURIConstants.SAML_HTTP_REDIRECT_BINDING.get();

			String assertionConsumerServiceUrl = request.getRedirectUri();

			if (getConfig().isPostBindingResponse()) {
				protocolBinding = JBossSAMLURIConstants.SAML_HTTP_POST_BINDING.get();
			}

			SAML2RequestedAuthnContextBuilder requestedAuthnContext = new SAML2RequestedAuthnContextBuilder()
					.setComparison(getConfig().getAuthnContextComparisonType());

			requestedAuthnContext.addAuthnContextClassRef(getConfig().getLevelOfAssurance());

			for (String authnContextClassRef : getAuthnContextClassRefUris())
				requestedAuthnContext.addAuthnContextClassRef(authnContextClassRef);

			for (String authnContextDeclRef : getAuthnContextDeclRefUris())
				requestedAuthnContext.addAuthnContextDeclRef(authnContextDeclRef);

			Integer attributeConsumingServiceIndex = getConfig().getAttributeConsumingServiceIndex();

			String loginHint = getConfig().isLoginHint()
					? request.getAuthenticationSession().getClientNote(OIDCLoginProtocol.LOGIN_HINT_PARAM)
					: null;
			Boolean allowCreate = null;
			if (getConfig().getConfig().get(SAMLIdentityProviderConfig.ALLOW_CREATE) == null
					|| getConfig().isAllowCreate())
				allowCreate = Boolean.TRUE;
            LoginProtocol protocol = session.getProvider(LoginProtocol.class, request.getAuthenticationSession().getProtocol());
            Boolean forceAuthn = getConfig().isForceAuthn();
            if (protocol.requireReauthentication(null, request.getAuthenticationSession()))
                forceAuthn = Boolean.TRUE;

			SAML2AuthnRequestBuilder authnRequestBuilder = new SAML2AuthnRequestBuilder()
					.assertionConsumerUrl(assertionConsumerServiceUrl)
					.destination(destinationUrl)
					.issuer(issuerURL)
					.forceAuthn(forceAuthn)
					.protocolBinding(protocolBinding)
					.nameIdPolicy(SAML2NameIDPolicyBuilder.format(nameIDPolicyFormat).setAllowCreate(allowCreate))
					.attributeConsumingServiceIndex(attributeConsumingServiceIndex)
					.requestedAuthnContext(requestedAuthnContext)
					.subject(loginHint);

			// eIDAS specific action, add the extensions
			authnRequestBuilder.addExtension(new EidasAuthnExtensionGenerator(getConfig()));
			
			// eIDAS specific action, try to figure out citizen's country. This should be set using a CitizenCountrySelectorAuthenticatorForm
			// in the login flow.
			String country = request.getAuthenticationSession().getAuthNote(CitizenCountrySelectorAuthenticator.CITIZEN_COUNTRY);
			if (country == null) {
				String requestedCountry = request.getAuthenticationSession().getClientNote("client_request_param_country");
				if(requestedCountry != null && this.validateCountry(request, requestedCountry)){
					country = requestedCountry;
				}
			}
			logger.debug("Citizen Country selected=" + country);

			EidasJaxrsSAML2BindingBuilder binding = new EidasJaxrsSAML2BindingBuilder(session)
					.relayState(request.getState().getEncoded())
					.country(country);
			boolean postBinding = getConfig().isPostBindingAuthnRequest();

			if (getConfig().isWantAuthnRequestsSigned()) {
				KeyManager.ActiveRsaKey keys = session.keys().getActiveRsaKey(realm);

				String keyName = getConfig().getXmlSigKeyInfoKeyNameTransformer().getKeyName(keys.getKid(),
						keys.getCertificate());
				binding.signWith(keyName, keys.getPrivateKey(), keys.getPublicKey(), keys.getCertificate())
						.signatureAlgorithm(getSignatureAlgorithm()).signDocument();
				if (!postBinding && getConfig().isAddExtensionsElementWithKeyInfo()) { // Only include extension if
																						// REDIRECT binding and signing
																						// whole SAML protocol message
					authnRequestBuilder.addExtension(new KeycloakKeySamlExtensionGenerator(keyName));
				}
			}

			AuthnRequestType authnRequest = authnRequestBuilder.createAuthnRequest();

			for (Iterator<SamlAuthenticationPreprocessor> it = SamlSessionUtils
					.getSamlAuthenticationPreprocessorIterator(session); it.hasNext();) {
				authnRequest = it.next().beforeSendingLoginRequest(authnRequest, request.getAuthenticationSession());
			}

			if (authnRequest.getDestination() != null) {
				destinationUrl = authnRequest.getDestination().toString();
			}

			// Save the current RequestID in the Auth Session as we need to verify it
			// against the ID returned from the IdP
			request.getAuthenticationSession().setClientNote(SamlProtocol.SAML_REQUEST_ID_BROKER, authnRequest.getID());

			if (postBinding) {
				return binding.postBinding(authnRequestBuilder.toDocument()).request(destinationUrl);
			} else {
				return binding.redirectBinding(authnRequestBuilder.toDocument()).request(destinationUrl);
			}
		} catch (Exception e) {
			throw new IdentityBrokerException("Could not create authentication request.", e);
		}
	}

	@Override
	public IdentityProviderDataMarshaller getMarshaller() {
		return new EidasSAMLDataMarshaller();
	}

	@Override
	public Response export(UriInfo uriInfo, RealmModel realm, String format) {
		try {
			URI authnResponseBinding = JBossSAMLURIConstants.SAML_HTTP_REDIRECT_BINDING.getUri();

			if (getConfig().isPostBindingAuthnRequest()) {
				authnResponseBinding = JBossSAMLURIConstants.SAML_HTTP_POST_BINDING.getUri();
			}

			URI logoutBinding = JBossSAMLURIConstants.SAML_HTTP_REDIRECT_BINDING.getUri();

			if (getConfig().isPostBindingLogout()) {
                logoutBinding = JBossSAMLURIConstants.SAML_HTTP_POST_BINDING.getUri();
            }

			URI endpoint = uriInfo.getBaseUriBuilder()
					.path("realms").path(realm.getName())
					.path("broker")
					.path(getConfig().getAlias())
					.path("endpoint")
					.build();

			boolean wantAuthnRequestsSigned = getConfig().isWantAuthnRequestsSigned();
			boolean wantAssertionsSigned = getConfig().isWantAssertionsSigned();
			boolean wantAssertionsEncrypted = getConfig().isWantAssertionsEncrypted();
			String entityId = getEntityId(uriInfo, realm);
			String nameIDPolicyFormat = getConfig().getNameIDPolicyFormat();
			
			
            // We export all keys for algorithm RS256, both active and passive so IDP is able to verify signature even
            //  if a key rotation happens in the meantime
            List<KeyDescriptorType> signingKeys = 
            		session.keys().getKeysStream(realm, KeyUse.SIG, Algorithm.RS256)
                    .filter(key -> key.getCertificate() != null)
                    .sorted(SamlService::compareKeys)
                    .map(key -> {
                        try {
                            return SPMetadataDescriptor.buildKeyInfoElement(key.getKid(), PemUtils.encodeCertificate(key.getCertificate()));
                        } catch (ParserConfigurationException e) {
                            logger.warn("Failed to export SAML SP Metadata!", e);
                            throw new RuntimeException(e);
                        }
                    })
                    .map(key -> SPMetadataDescriptor.buildKeyDescriptorType(key, KeyTypes.SIGNING, null))
                    .collect(Collectors.toList());			

            // We export only active ENC keys so IDP uses different key as soon as possible if a key rotation happens
            String encAlg = getConfig().getEncryptionAlgorithm();
            List<KeyDescriptorType> encryptionKeys = session.keys().getKeysStream(realm)
                    .filter(key -> key.getStatus().isActive() && KeyUse.ENC.equals(key.getUse())
                            && (encAlg == null || Objects.equals(encAlg, key.getAlgorithmOrDefault()))
                            && SAMLEncryptionAlgorithms.forKeycloakIdentifier(key.getAlgorithm()) != null
                            && key.getCertificate() != null)
                    .sorted(SamlService::compareKeys)
                    .map(key -> {
                        Element keyInfo;
                        try {
                            keyInfo = SPMetadataDescriptor.buildKeyInfoElement(key.getKid(), PemUtils.encodeCertificate(key.getCertificate()));
                        } catch (ParserConfigurationException e) {
                            logger.warn("Failed to export SAML SP Metadata!", e);
                            throw new RuntimeException(e);
                        }

                        return SPMetadataDescriptor.buildKeyDescriptorType(keyInfo, KeyTypes.ENCRYPTION, SAMLEncryptionAlgorithms.forKeycloakIdentifier(key.getAlgorithm()).getXmlEncIdentifiers());
                    })
                    .collect(Collectors.toList());
			
			// Prepare the metadata descriptor model
			StringWriter sw = new StringWriter();
			XMLStreamWriter writer = StaxUtil.getXMLStreamWriter(sw);
			SAMLMetadataWriter metadataWriter = new EidasSAMLMetadataWriter(writer);

			EntityDescriptorType entityDescriptor = SPMetadataDescriptor.buildSPDescriptor(
                authnResponseBinding, logoutBinding, endpoint, endpoint,
                wantAuthnRequestsSigned, wantAssertionsSigned, wantAssertionsEncrypted,
                entityId, nameIDPolicyFormat, signingKeys, encryptionKeys);

			// Create the AttributeConsumingService if at least one attribute importer mapper exists
            List<Entry<IdentityProviderMapperModel, SamlMetadataDescriptorUpdater>> metadataAttrProviders = new ArrayList<>();
            realm.getIdentityProviderMappersByAliasStream(getConfig().getAlias())
                .forEach(mapper -> {
                    IdentityProviderMapper target = (IdentityProviderMapper) session.getKeycloakSessionFactory().getProviderFactory(IdentityProviderMapper.class, mapper.getIdentityProviderMapper());
                    if (target instanceof SamlMetadataDescriptorUpdater)
                        metadataAttrProviders.add(new java.util.AbstractMap.SimpleEntry<>(mapper, (SamlMetadataDescriptorUpdater)target));
                });		
            
            
            if (!metadataAttrProviders.isEmpty()) {
                int attributeConsumingServiceIndex = getConfig().getAttributeConsumingServiceIndex() != null ? getConfig().getAttributeConsumingServiceIndex() : 1;
                String attributeConsumingServiceName = getConfig().getAttributeConsumingServiceName();
                //default value for attributeConsumingServiceName
                if (attributeConsumingServiceName == null)
                    attributeConsumingServiceName = realm.getDisplayName() != null ? realm.getDisplayName() : realm.getName() ;
                AttributeConsumingServiceType attributeConsumingService = new AttributeConsumingServiceType(attributeConsumingServiceIndex);
                attributeConsumingService.setIsDefault(true);

                String currentLocale = realm.getDefaultLocale() == null ? "en" : realm.getDefaultLocale();
                LocalizedNameType attributeConsumingServiceNameElement = new LocalizedNameType(currentLocale);
                attributeConsumingServiceNameElement.setValue(attributeConsumingServiceName);
                attributeConsumingService.addServiceName(attributeConsumingServiceNameElement);

                // Look for the SP descriptor and add the attribute consuming service
                for (EntityDescriptorType.EDTChoiceType choiceType : entityDescriptor.getChoiceType()) {
                    List<EntityDescriptorType.EDTDescriptorChoiceType> descriptors = choiceType.getDescriptors();
                    for (EntityDescriptorType.EDTDescriptorChoiceType descriptor : descriptors) {
                        descriptor.getSpDescriptor().addAttributeConsumerService(attributeConsumingService);
                    }
                }

                // Add the attribute mappers
                metadataAttrProviders.forEach(mapper -> {
                    SamlMetadataDescriptorUpdater metadataAttrProvider = mapper.getValue();
                    metadataAttrProvider.updateMetadata(mapper.getKey(), entityDescriptor);
                });
            }
            
			// Eidas Extra Stuff
 			// If node country is defined, look for the SP description and add it
			String nodeCountry = getConfig().getServiceProviderCountryOfOrigin();
			if (!StringUtil.isNullOrEmpty(nodeCountry)) {
				for (EntityDescriptorType.EDTChoiceType choiceType : entityDescriptor.getChoiceType()) {
					List<EntityDescriptorType.EDTDescriptorChoiceType> descriptors = choiceType.getDescriptors();

					if (descriptors != null) {
						for (EntityDescriptorType.EDTDescriptorChoiceType descriptor : descriptors) {
							SPSSODescriptorType spDescriptor = descriptor.getSpDescriptor();
							if (spDescriptor != null) {
								updateExtensionsType(spDescriptor, nodeCountry);
							}
						}
					}
				}
			}
           
            // Write the metadata and export it to a string
            metadataWriter.writeEntityDescriptor(entityDescriptor);

            String descriptor = sw.toString();

            // Metadata signing
            if (getConfig().isSignSpMetadata())
            {
                KeyManager.ActiveRsaKey activeKey = session.keys().getActiveRsaKey(realm);
				X509Certificate certificate = activeKey.getCertificate();
                String keyName = getConfig().getXmlSigKeyInfoKeyNameTransformer().getKeyName(activeKey.getKid(), certificate);
                KeyPair keyPair = new KeyPair(activeKey.getPublicKey(), activeKey.getPrivateKey());

                Document metadataDocument = DocumentUtil.getDocument(descriptor);
                SAML2Signature signatureHelper = new SAML2Signature();
                signatureHelper.setSignatureMethod(getSignatureAlgorithm().getXmlSignatureMethod());
                signatureHelper.setDigestMethod(getSignatureAlgorithm().getXmlSignatureDigestMethod());
				signatureHelper.setX509Certificate(certificate);

                Node nextSibling = metadataDocument.getDocumentElement().getFirstChild();
                signatureHelper.setNextSibling(nextSibling);

                signatureHelper.signSAMLDocument(metadataDocument, keyName, keyPair, CanonicalizationMethod.EXCLUSIVE);

                descriptor = DocumentUtil.getDocumentAsString(metadataDocument);
            }

            return Response.ok(descriptor, MediaType.APPLICATION_XML_TYPE).build();
			
		} catch (Exception e) {
			logger.warn("Failed to export SAML SP Metadata!", e);
			throw new RuntimeException(e);
		}
	}

	private List<String> getAuthnContextClassRefUris() {
		String authnContextClassRefs = getConfig().getAuthnContextClassRefs();
		if (authnContextClassRefs == null || authnContextClassRefs.isEmpty())
			return new LinkedList<String>();

		try {
			return Arrays.asList(JsonSerialization.readValue(authnContextClassRefs, String[].class));
		} catch (Exception e) {
			logger.warn("Could not json-deserialize AuthContextClassRefs config entry: " + authnContextClassRefs, e);
			return new LinkedList<String>();
		}
	}

	private List<String> getAuthnContextDeclRefUris() {
		String authnContextDeclRefs = getConfig().getAuthnContextDeclRefs();
		if (authnContextDeclRefs == null || authnContextDeclRefs.isEmpty())
			return new LinkedList<String>();

		try {
			return Arrays.asList(JsonSerialization.readValue(authnContextDeclRefs, String[].class));
		} catch (Exception e) {
			logger.warn("Could not json-deserialize AuthContextDeclRefs config entry: " + authnContextDeclRefs, e);
			return new LinkedList<String>();
		}
	}

	private String getEntityId(UriInfo uriInfo, RealmModel realm) {
		String configEntityId = getConfig().getEntityId();

		if (configEntityId == null || configEntityId.isEmpty())
			return UriBuilder.fromUri(uriInfo.getBaseUri()).path("realms").path(realm.getName()).build().toString();
		else
			return configEntityId;
	}

	private void updateExtensionsType(SPSSODescriptorType spDescriptor, String nodeCountry) {
		ExtensionsType extensions = spDescriptor.getExtensions();
		if (extensions == null) {
			extensions = new ExtensionsType();
			spDescriptor.setExtensions(extensions);
		}
		extensions.addExtension(new EidasNodeCountryExtensionGenerator(nodeCountry));
	}

	public boolean validateCountry(AuthenticationRequest request, String country) {
		AuthenticatorConfigModel countriesConfig = request.getRealm().getAuthenticatorConfigByAlias("Countries");
		if (countriesConfig == null || countriesConfig.getConfig() == null) {
			// No country list configured: no country can be validated against it.
			return false;
		}
		String countriesList = countriesConfig.getConfig()
				.get(CitizenCountrySelectorAuthenticatorFactory.CITIZEN_COUNTRY_LIST);
		List<String> countries;

		if (countriesList == null) {
			countries = new ArrayList<>();
		} else {
			countries = Arrays.asList(countriesList.split("##"));
		}
		return countries.contains(country);
	}
}
